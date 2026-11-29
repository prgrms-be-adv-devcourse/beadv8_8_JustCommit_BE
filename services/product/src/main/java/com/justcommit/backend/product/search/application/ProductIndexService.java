package com.justcommit.backend.product.search.application;

import com.justcommit.backend.product.ProductStatus;
import com.justcommit.backend.product.product.domain.Product;
import com.justcommit.backend.product.product.infrastructure.ProductRepository;
import com.justcommit.backend.product.search.application.ProductSearchIndex.BulkResult;
import com.justcommit.backend.product.search.application.ProductSearchIndex.IndexedVersion;
import com.justcommit.backend.product.search.application.ProductSearchIndex.Write;
import com.justcommit.backend.product.search.domain.SearchIndexJobPhase;
import com.justcommit.backend.product.species.domain.SpeciesAlias;
import com.justcommit.backend.product.species.infrastructure.SpeciesRepository;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;

/**
 * DB(원본) → OpenSearch(복사본) 동기화 (docs/flows/search-recommend.md 「검색 색인」, ADR 0005).
 *
 * <p>이벤트 payload는 믿지 않고 「이 상품이 바뀌었다」는 신호로만 쓴다. 매번 DB에서 최신 상품 · 품종명 · 별칭 · 학명을 읽어
 * 문서를 통째로 덮어쓰므로, 같은 이벤트가 두 번 오거나 순서가 바뀌어도 마지막 결과는 DB와 같다.
 *
 * <p>트랜잭션을 걸지 않는다: DB 조회는 저장소 메서드마다 짧게 끝내고, OpenSearch 호출(최대 수 초) 동안 DB 연결을 잡지 않으려고.
 *
 * <p>전체 색인 · 무중단 재색인은 잠그지 않는다. 서버 간 잠금 · 작업 기록 · 비동기 실행은 {@link SearchIndexJobService}가 맡는다 (#563).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProductIndexService {

    // 전체 색인 한 번에 읽고 보내는 상품 수 (bulk 요청 하나의 크기)
    static final int BATCH_SIZE = 500;

    private final ProductRepository productRepository;
    private final SpeciesRepository speciesRepository;
    private final ProductSearchIndex searchIndex;

    // 이벤트 한 건: 이 상품의 문서를 DB 최신 값으로 맞춤. OpenSearch 오류는 그대로 던져 공통 재시도 · DLT로 보냄
    public void sync(Long productId) {
        Optional<Product> found = productRepository.findWithSpeciesById(productId);
        if (found.isEmpty()) {
            // 상품 행은 지우지 않으므로(삭제도 DELETED 상태) 정상이라면 없음. 다시 해도 같으니 재시도하지 않고 남김
            log.warn("색인할 상품이 DB에 없어 건너뜀: productId={}", productId);
            return;
        }
        Product product = found.get();
        if (product.getStatus() == ProductStatus.DELETED) {
            searchIndex.delete(productId, product.getVersion());
            log.info("상품 문서 삭제: productId={}, version={}", productId, product.getVersion());
            return;
        }
        searchIndex.save(ProductDocument.of(product, aliasesBySpecies(List.of(product)).getOrDefault(
                product.getSpecies().getId(), List.of())), product.getVersion());
        log.info("상품 문서 색인: productId={}, status={}, hidden={}, version={}",
                productId, product.getStatus(), product.isHiddenFromBuyers(), product.getVersion());
    }

    /**
     * 전체 색인: DB의 모든 상품을 id 순서로 BATCH_SIZE개씩 읽어 bulk로 보낸다.
     * 처음 띄울 때 · 인덱스를 다시 만들 때 · 이벤트가 DLT로 빠져 문서가 어긋났을 때 쓴다.
     * 삭제 상품은 문서를 지우고(남아 있던 문서 정리), 나머지는 덮어쓴다. 여러 번 돌려도 결과가 같다.
     */
    public ReindexResult reindexAll(IndexProgress progress) {
        return reindex(searchIndex::bulk, progress);
    }

    // 작업 기록 · 잠금 없이 (테스트용, 운영 경로는 SearchIndexJobService)
    public ReindexResult reindexAll() {
        return reindexAll(IndexProgress.NONE);
    }

    /**
     * 무중단 재색인 (#487): 매핑 · 분석기를 바꿨거나 별칭 · 학명 데이터가 바뀌었을 때 검색을 멈추지 않고 인덱스를 새로 만든다.
     *
     * <ol>
     *   <li>지금 매핑으로 다음 번호의 인덱스(products_v{n+1}, 작업으로 실행하면 products_v{n+1}_j{작업 ID})를 alias 없이 만든다. 그동안 검색 · 이벤트 색인은 옛 인덱스로 계속 간다.</li>
     *   <li>DB 전체를 새 인덱스에 채운다. 실패한 건이 있으면 새 인덱스를 지우고 멈춘다 (alias는 그대로라 검색에 영향 없음).</li>
     *   <li>새 인덱스를 refresh해 채운 문서가 모두 검색되게 한 뒤, alias를 한 요청으로 새 인덱스로 옮긴다
     *       (refresh 전에 옮기면 최대 1초 동안 일부만 검색됨).</li>
     *   <li>채우는 동안 옛 인덱스로 간 변경을 맞추려고 alias(이제 새 인덱스)에 전체 색인을 한 번 더 한다.
     *       외부 버전이라 이미 같은 버전인 문서는 건너뛰고, 그사이 바뀐 상품만 반영된다.</li>
     *   <li>옛 인덱스를 지운다. 따라잡기 색인에 실패한 건이 있으면 그 상품의 최신 값이 옛 인덱스에만 있을 수 있어 지우지 않는다
     *       (전체 색인을 다시 돌려 맞춘 뒤 직접 지움). 삭제가 실패해도 검색에는 영향이 없어 경고만 남긴다.</li>
     * </ol>
     */
    public RebuildResult rebuild(IndexProgress progress) {
        String previous = searchIndex.currentIndex();
        String next = searchIndex.createNextIndex(previous, progress.jobId());
        log.info("상품 검색 무중단 재색인 시작: {} → {}", previous, next);

        ReindexResult filled;
        try {
            progress.phase(SearchIndexJobPhase.FILLING, previous, next);
            filled = reindex(writes -> searchIndex.bulkInto(next, writes), progress);
            if (filled.failed() > 0) {
                throw new IllegalStateException("새 인덱스 " + next + "를 채우다 " + filled.failed()
                        + "건이 실패해 재색인을 멈춤 (alias는 " + previous + " 그대로, 로그 확인 후 다시 실행)");
            }
            searchIndex.refresh(next);
            // alias를 옮기기 바로 앞에서 작업이 아직 살아 있는지 확인 (실패 처리됐으면 여기서 멈춰 옮기지 않음).
            // 이 단계부터는 정리 작업이 새 인덱스를 지우지 않아, 이 확인 뒤에 실패 처리돼도 방금 옮긴 인덱스가 지워지지 않는다
            progress.phase(SearchIndexJobPhase.SWITCHING_ALIAS, previous, next);
        } catch (SearchIndexJobAbandonedException e) {
            // 죽은 작업으로 실패 처리됨: 새 인덱스는 실패 처리한 쪽이 지운다. 그 뒤 다음 재색인이 같은 이름으로 이미 만들었을 수 있어 여기서 지우지 않음
            throw e;
        } catch (RuntimeException e) {
            discard(next);
            throw e;
        }

        searchIndex.switchAlias(previous, next);
        log.info("상품 검색 alias를 {}에서 {}로 옮김", previous, next);
        progress.phase(SearchIndexJobPhase.CATCHING_UP, previous, next);
        ReindexResult caughtUp = reindex(searchIndex::bulk, progress);

        boolean previousDeleted = false;
        if (caughtUp.failed() > 0) {
            log.warn("따라잡기 색인 중 {}건이 실패해 옛 인덱스 {}를 남겨 둠 (전체 색인을 다시 실행해 맞춘 뒤 직접 지움)",
                    caughtUp.failed(), previous);
        } else {
            progress.phase(SearchIndexJobPhase.CLEANING_UP, previous, next);
            try {
                searchIndex.deleteIndex(previous);
                previousDeleted = true;
            } catch (RuntimeException e) {
                log.warn("옛 상품 검색 인덱스 {}를 지우지 못함 (검색에는 영향 없음, 직접 지워야 함)", previous, e);
            }
        }
        RebuildResult result = new RebuildResult(previous, next, filled, caughtUp, previousDeleted);
        log.info("상품 검색 무중단 재색인 끝: {}", result);
        return result;
    }

    // 작업 기록 · 잠금 없이 (테스트용, 운영 경로는 SearchIndexJobService)
    public RebuildResult rebuild() {
        return rebuild(IndexProgress.NONE);
    }

    /**
     * 정합성 점검 (#637): DB와 alias 문서의 버전(외부 버전 = 상품 version)을 비교해 어긋난 것만 고친다.
     * 이벤트 색인이 DLT로 빠졌거나 Outbox 발행을 포기해 문서가 늦은 경우를 하루 안에 맞추려고. 전체 색인과 달리 맞는 문서는 쓰지 않는다.
     *
     * <ol>
     *   <li>DB 상품을 id 순서로 500개씩 읽고, 같은 id의 문서 버전을 한 요청으로 읽는다.
     *       삭제 상품인데 문서가 있으면 지우고, 그 밖의 상품인데 문서가 없거나 버전이 DB보다 작으면 다시 색인한다.
     *       숨김 · 검수 중 상품도 문서를 두고 검색할 때 거르므로(#486) 버전만 맞으면 된다.
     *       문서 버전이 DB보다 크면 읽는 사이 이벤트 색인이 더 새 값을 쓴 것이라 그대로 둔다.</li>
     *   <li>문서를 id 순서로 500개씩 훑어 DB에 행이 없는 상품의 문서를 지운다
     *       (상품 행은 지우지 않으므로 정상이면 0건, 상품 DB를 비우고 다시 시작했을 때 남은 문서 정리).</li>
     * </ol>
     * 고치는 쓰기도 외부 버전이라, 점검과 이벤트 색인이 겹쳐도 옛 값이 새 값을 덮지 않는다.
     * 품종명 · 별칭 · 학명만 바뀐 경우는 상품 버전이 그대로라 찾지 못한다 (그때는 무중단 재색인).
     */
    public ConsistencyResult checkConsistency(IndexProgress progress) {
        long lastId = 0;
        int compared = 0;
        int reindexed = 0;
        int deleted = 0;
        int skipped = 0;
        int failed = 0;
        while (true) {
            List<Product> products = productRepository.findByIdGreaterThanOrderByIdAsc(lastId, Limit.of(BATCH_SIZE));
            if (products.isEmpty()) {
                break;
            }
            Map<Long, Long> indexed = searchIndex.versions(products.stream().map(Product::getId).toList());
            List<Product> toSave = new ArrayList<>();
            List<Write> deletes = new ArrayList<>();
            for (Product product : products) {
                Long version = indexed.get(product.getId());
                if (product.getStatus() == ProductStatus.DELETED) {
                    if (version != null) {
                        deletes.add(Write.delete(product.getId(), product.getVersion()));
                    }
                } else if (version == null || version < product.getVersion()) {
                    toSave.add(product);
                }
            }
            Map<Long, List<String>> aliases = toSave.isEmpty() ? Map.of() : aliasesBySpecies(toSave);
            List<Write> saves = toSave.stream()
                    .map(product -> Write.save(ProductDocument.of(product,
                            aliases.getOrDefault(product.getSpecies().getId(), List.of())), product.getVersion()))
                    .toList();
            // 지표에 실제로 반영된 수를 종류별로 남기려고 삭제 · 색인을 따로 보낸다 (어긋난 문서가 있을 때만 요청이 나감)
            BulkResult deleteResult = searchIndex.bulk(deletes);
            BulkResult saveResult = searchIndex.bulk(saves);
            int sent = deletes.size() + saves.size();
            if (sent > 0) {
                // 어긋난 원인을 찾을 때 리스너 실패 로그 · DLT · Outbox FAILED와 맞춰 볼 id
                log.warn("검색 정합성 점검: 어긋난 상품 문서 고침 (다시 색인 {}/{}, 삭제 {}/{}, 반영/보냄): productIds={}",
                        saveResult.applied(), saves.size(), deleteResult.applied(), deletes.size(),
                        Stream.concat(deletes.stream(), saves.stream()).map(Write::productId).toList());
            }
            compared += products.size();
            reindexed += saveResult.applied();
            deleted += deleteResult.applied();
            skipped += deleteResult.skipped() + saveResult.skipped();
            int batchFailed = deleteResult.failed() + saveResult.failed();
            failed += batchFailed;
            lastId = products.getLast().getId();
            // 비교 수 · 그중 맞아서(또는 더 새 버전이 이미 있어) 그대로 둔 수 · 고치다 실패한 수 + 하트비트
            progress.batch(products.size(),
                    products.size() - sent + deleteResult.skipped() + saveResult.skipped(), batchFailed);
        }

        long lastDocId = 0;
        int orphans = 0;
        while (true) {
            List<IndexedVersion> documents = searchIndex.scan(lastDocId, BATCH_SIZE);
            if (documents.isEmpty()) {
                break;
            }
            Set<Long> existing = new HashSet<>(productRepository.findExistingIds(
                    documents.stream().map(IndexedVersion::productId).toList()));
            // 삭제는 저장된 버전보다 커야 반영되므로 문서 버전 + 1
            List<Write> writes = documents.stream()
                    .filter(document -> !existing.contains(document.productId()))
                    .map(document -> Write.delete(document.productId(), document.version() + 1))
                    .toList();
            BulkResult result = searchIndex.bulk(writes);
            if (!writes.isEmpty()) {
                log.warn("검색 정합성 점검: DB에 없는 상품의 문서 {}건 삭제: productIds={}",
                        writes.size(), writes.stream().map(Write::productId).toList());
            }
            orphans += result.applied();
            skipped += result.skipped();
            failed += result.failed();
            lastDocId = documents.getLast().productId();
            // 문서 훑기는 비교 수에 넣지 않고 실패 수 · 하트비트만
            progress.batch(0, 0, result.failed());
        }
        ConsistencyResult result = new ConsistencyResult(compared, reindexed, deleted, orphans, skipped, failed);
        log.info("검색 정합성 점검 끝: {}", result);
        return result;
    }

    // 다 채우지 못한 새 인덱스는 지운다 (다음 재색인이 같은 이름으로 다시 만들 수 있게)
    private void discard(String index) {
        try {
            searchIndex.deleteIndex(index);
        } catch (RuntimeException e) {
            log.warn("채우지 못한 상품 검색 인덱스 {}를 지우지 못함 (다음 재색인 전에 직접 지워야 함)", index, e);
        }
    }

    // DB의 모든 상품을 id 순서로 BATCH_SIZE개씩 읽어 writer로 보낸다 (alias 또는 재색인 중인 새 인덱스)
    private ReindexResult reindex(Function<List<Write>, BulkResult> writer, IndexProgress progress) {
        long lastId = 0;
        int indexed = 0;
        int deleted = 0;
        int skipped = 0;
        int failed = 0;
        while (true) {
            List<Product> products = productRepository.findByIdGreaterThanOrderByIdAsc(lastId, Limit.of(BATCH_SIZE));
            if (products.isEmpty()) {
                break;
            }
            Map<Long, List<String>> aliases = aliasesBySpecies(products);
            List<Write> writes = new ArrayList<>(products.size());
            int batchDeleted = 0;
            for (Product product : products) {
                if (product.getStatus() == ProductStatus.DELETED) {
                    writes.add(Write.delete(product.getId(), product.getVersion()));
                    batchDeleted++;
                } else {
                    ProductDocument document = ProductDocument.of(product,
                            aliases.getOrDefault(product.getSpecies().getId(), List.of()));
                    writes.add(Write.save(document, product.getVersion()));
                }
            }
            BulkResult result;
            try {
                result = writer.apply(writes);
            } catch (RuntimeException e) {
                // 중간 배치에서 연결이 끊기면 그때까지 끝낸 범위를 남긴다 (멱등이라 처음부터 다시 실행하면 됨)
                log.error("상품 전체 색인 중단: 끝낸 마지막 productId={}, 지금까지 indexed={}, deleted={}, skipped={}, failed={}",
                        lastId, indexed, deleted, skipped, failed, e);
                throw e;
            }
            indexed += writes.size() - batchDeleted;
            deleted += batchDeleted;
            skipped += result.skipped();
            failed += result.failed();
            lastId = products.getLast().getId();
            // 처리 수 · 하트비트 기록 (작업이 이미 실패 처리됐으면 여기서 멈춤)
            progress.batch(writes.size(), result.skipped(), result.failed());
        }
        ReindexResult result = new ReindexResult(indexed, deleted, skipped, failed);
        log.info("상품 전체 색인 끝: {}", result);
        return result;
    }

    // 품종 id → 별칭 목록 (한 번의 쿼리로, 상품마다 별칭을 따로 읽지 않게)
    private Map<Long, List<String>> aliasesBySpecies(Collection<Product> products) {
        List<Long> speciesIds = products.stream().map(product -> product.getSpecies().getId()).distinct().toList();
        return speciesRepository.findAliasesBySpeciesIds(speciesIds).stream()
                .collect(Collectors.groupingBy(alias -> alias.getSpecies().getId(),
                        Collectors.mapping(SpeciesAlias::getAlias, Collectors.toList())));
    }

    /**
     * 전체 색인 결과. indexed · deleted는 보낸 수이고, 그중 skipped는 같거나 더 새 버전이 이미 있어 건너뛴 수,
     * failed는 OpenSearch가 거절한 수 (0이 아니면 로그를 보고 다시 실행)
     */
    public record ReindexResult(int indexed, int deleted, int skipped, int failed) {
    }

    /**
     * 정합성 점검 결과. compared는 비교한 DB 상품 수, reindexed · deleted · orphansDeleted는 실제로 반영된 수
     * (다시 색인 · 삭제 상품 문서 삭제 · DB에 없는 상품 문서 삭제). 고치려고 보냈지만 그사이 이벤트 색인이 더 새 버전을 써서
     * 건너뛴 수는 skipped, OpenSearch가 거절한 수는 failed로 따로 센다 (reindexed 등에 들어가지 않음)
     */
    public record ConsistencyResult(int compared, int reindexed, int deleted, int orphansDeleted, int skipped,
                                    int failed) {

        // 실제로 고친 문서 수
        public int repaired() {
            return reindexed + deleted + orphansDeleted;
        }
    }

    /**
     * 무중단 재색인 결과. filled는 새 인덱스를 채운 결과, caughtUp은 alias를 옮긴 뒤 그사이 바뀐 상품을 맞춘 결과
     * (대부분 skipped), previousDeleted가 false면 옛 인덱스를 직접 지워야 함
     */
    public record RebuildResult(String previousIndex, String currentIndex, ReindexResult filled,
                                ReindexResult caughtUp, boolean previousDeleted) {
    }
}
