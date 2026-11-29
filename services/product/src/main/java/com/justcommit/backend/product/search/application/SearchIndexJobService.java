package com.justcommit.backend.product.search.application;

import com.justcommit.backend.common.exception.BusinessException;
import com.justcommit.backend.product.exception.ProductErrorCode;
import com.justcommit.backend.product.product.infrastructure.ProductRepository;
import com.justcommit.backend.product.search.application.ProductIndexService.ConsistencyResult;
import com.justcommit.backend.product.search.application.ProductIndexService.RebuildResult;
import com.justcommit.backend.product.search.application.ProductIndexService.ReindexResult;
import com.justcommit.backend.product.search.application.SearchIndexJobTracker.JobProgress;
import com.justcommit.backend.product.search.domain.SearchIndexJob;
import com.justcommit.backend.product.search.domain.SearchIndexJobPhase;
import com.justcommit.backend.product.search.domain.SearchIndexJobType;
import com.justcommit.backend.product.search.infrastructure.SearchIndexJobRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.task.TaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

/**
 * 상품 검색 전체 색인 · 무중단 재색인을 작업으로 기록하고 실행한다 (#563, docs/flows/search-recommend.md 「매핑 변경」).
 *
 * <ul>
 *   <li>잠금: 작업 행을 INSERT할 때 「끝나지 않은 작업은 하나만」 유니크 인덱스(V15)가 걸려, 다른 서버에서 동시에 요청해도
 *       하나만 등록되고 나머지는 409 SEARCH_INDEXING_IN_PROGRESS. 잠금을 쥔 동안 DB 연결을 잡고 있지 않는다
 *       (Postgres advisory lock은 세션 잠금이라 작업 내내 연결 하나를 잡아야 해서 쓰지 않음).</li>
 *   <li>죽은 작업: 실행 중인 서버는 배치마다 · 단계가 바뀔 때마다 하트비트를 갱신한다. staleAfter 동안 갱신이 없으면 서버가 죽은 것으로 보고
 *       다음 요청 · 정리 스케줄러가 실패 처리해 잠금을 푼다 ({@link #failStaleJobs}). 하트비트 사이에는 DB 조회 한 번과
 *       OpenSearch 호출 한 번(bulk · refresh · alias 이동 · 삭제, 정합성 점검은 버전 읽기 + bulk 두 번, 모두 읽기 타임아웃 2초)만 있어 기본 2분이면 살아 있는 작업을 잘못 실패 처리하지 않는다.
 *       읽기 타임아웃을 크게 늘리면 staleAfter도 그보다 넉넉히 늘린다.</li>
 *   <li>전체 색인은 지금처럼 요청 스레드에서 실행하고 결과를 응답하며, 재색인은 등록만 하고 별도 실행자에서 돈다.</li>
 * </ul>
 */
@Slf4j
@Service
public class SearchIndexJobService {

    private final SearchIndexJobRepository repository;
    private final SearchIndexJobTracker tracker;
    private final ProductIndexService indexService;
    private final ProductRepository productRepository;
    private final ProductSearchIndex searchIndex;
    private final TaskExecutor executor;
    private final Clock clock;
    private final Duration staleAfter;
    private final String worker;
    private final MeterRegistry meterRegistry;

    /** 정합성 점검이 고친 문서 수 (#637): {@code product_search_consistency_documents_total{result="reindexed|deleted|orphan_deleted|failed"}} */
    public static final String CONSISTENCY_METRIC = "product.search.consistency.documents";

    public SearchIndexJobService(SearchIndexJobRepository repository, SearchIndexJobTracker tracker,
                                 ProductIndexService indexService, ProductRepository productRepository,
                                 ProductSearchIndex searchIndex,
                                 @Qualifier("searchIndexJobExecutor") TaskExecutor executor, Clock clock,
                                 @Value("${custom.search.index-job.stale-after:PT2M}") Duration staleAfter,
                                 @Value("${custom.search.index-job.worker:}") String worker,
                                 MeterRegistry meterRegistry) {
        this.repository = repository;
        this.tracker = tracker;
        this.indexService = indexService;
        this.productRepository = productRepository;
        this.searchIndex = searchIndex;
        this.executor = executor;
        this.clock = clock;
        this.staleAfter = staleAfter;
        this.worker = worker.isBlank() ? hostName() : worker;
        this.meterRegistry = meterRegistry;
    }

    // 무중단 재색인 등록: 작업 행만 남기고 바로 돌려줌 (202). 실제 재색인은 실행자에서
    public SearchIndexJobStatus requestRebuild() {
        failStaleJobs();
        SearchIndexJob job = register(SearchIndexJob.queued(SearchIndexJobType.REBUILD, worker, now()));
        try {
            executor.execute(() -> runRebuild(job.getId()));
        } catch (TaskRejectedException e) {
            // 같은 서버에서 실패 처리된 옛 실행이 아직 실행자를 차지하고 있을 때
            tracker.fail(job.getId(), "실행자가 아직 이전 작업을 실행 중이라 시작하지 못함");
            throw new BusinessException(ProductErrorCode.SEARCH_INDEXING_IN_PROGRESS);
        }
        log.info("상품 검색 무중단 재색인 등록: jobId={}, worker={}", job.getId(), worker);
        return SearchIndexJobStatus.of(job);
    }

    /**
     * 정합성 점검 등록 (#637, 스케줄러가 부름): 재색인과 같은 작업 행 잠금이라 다른 색인 작업이 돌고 있으면 409로 등록하지 않는다.
     * 같은 회차(scheduledFor)가 이미 등록됐어도 409: 앞 파드가 점검을 끝낸 뒤 늦게 깬 파드가 다시 훑지 않게 (회차 유니크).
     * 점검은 수 분 걸릴 수 있어 스케줄러 스레드(Outbox 재전송과 같이 씀)를 잡지 않게 재색인 실행자에서 돈다
     */
    public SearchIndexJobStatus requestConsistencyCheck(LocalDateTime scheduledFor) {
        failStaleJobs();
        SearchIndexJob job = register(SearchIndexJob.scheduled(SearchIndexJobType.CONSISTENCY_CHECK, worker,
                scheduledFor, now()));
        try {
            executor.execute(() -> runConsistencyCheck(job.getId()));
        } catch (TaskRejectedException e) {
            tracker.fail(job.getId(), "실행자가 아직 이전 작업을 실행 중이라 시작하지 못함");
            throw new BusinessException(ProductErrorCode.SEARCH_INDEXING_IN_PROGRESS);
        }
        log.info("상품 검색 정합성 점검 등록: jobId={}, worker={}, scheduledFor={}", job.getId(), worker, scheduledFor);
        return SearchIndexJobStatus.of(job);
    }

    // 전체 색인: 작업 행으로 잠그고 요청 스레드에서 실행, 결과를 그대로 응답
    public ReindexResult reindexAll() {
        failStaleJobs();
        Long jobId = register(SearchIndexJob.started(SearchIndexJobType.REINDEX_ALL, worker,
                productRepository.count(), now())).getId();
        JobProgress progress = tracker.progress(jobId, SearchIndexJobPhase.FILLING);
        try {
            ReindexResult result = indexService.reindexAll(progress);
            tracker.complete(jobId, null);
            return result;
        } catch (RuntimeException e) {
            tracker.fail(jobId, reason(e, progress));
            throw e;
        }
    }

    public SearchIndexJobStatus status(Long jobId) {
        return repository.findById(jobId).map(SearchIndexJobStatus::of)
                .orElseThrow(() -> new BusinessException(ProductErrorCode.SEARCH_INDEX_JOB_NOT_FOUND));
    }

    public List<SearchIndexJobStatus> recent() {
        return repository.findTop10ByOrderByIdDesc().stream().map(SearchIndexJobStatus::of).toList();
    }

    /**
     * 하트비트가 staleAfter보다 오래 끊긴 작업을 실패 처리한다 (서버가 죽어 멈춘 작업의 잠금 풀기).
     * 새 인덱스를 채우던(FILLING) 재색인이면 쓰지 않을 새 인덱스를 지운다. alias를 옮기는 단계부터는 지우지 않는다 ({@link #discardAbandonedIndex}).
     * 다음 요청과 정리 스케줄러가 부르고, 여러 서버가 동시에 불러도 실패 처리는 한 곳만 한다.
     */
    public void failStaleJobs() {
        LocalDateTime threshold = now().minus(staleAfter);
        for (SearchIndexJob job : repository.findByFinishedAtIsNullAndHeartbeatAtBefore(threshold)) {
            String reason = "하트비트가 " + staleAfter.toSeconds() + "초 넘게 끊겨 실행 서버(" + job.getWorker()
                    + ")가 멈춘 것으로 보고 실패 처리" + afterSwitchNote(job.getPhase(), job.getPreviousIndex(),
                    job.getNextIndex());
            if (tracker.failIfStale(job.getId(), threshold, reason)) {
                discardAbandonedIndex(job);
            }
        }
    }

    private SearchIndexJob register(SearchIndexJob job) {
        try {
            return repository.saveAndFlush(job);
        } catch (DataIntegrityViolationException e) {
            throw new BusinessException(ProductErrorCode.SEARCH_INDEXING_IN_PROGRESS);
        }
    }

    private void runConsistencyCheck(Long jobId) {
        if (!start(jobId)) {
            return;
        }
        JobProgress progress = tracker.progress(jobId, SearchIndexJobPhase.FILLING);
        try {
            ConsistencyResult result = indexService.checkConsistency(progress);
            count("reindexed", result.reindexed());
            count("deleted", result.deleted());
            count("orphan_deleted", result.orphansDeleted());
            count("failed", result.failed());
            if (result.failed() > 0) {
                // 일부만 고쳤으면 실패로 남겨 작업 조회 · 로그에서 보이게. 고친 것은 그대로 반영돼 있고 다음 점검이 나머지를 다시 시도
                tracker.fail(jobId, "정합성 점검 중 " + result.failed() + "건을 고치지 못함 (로그 확인, 다음 점검에서 다시 시도)");
            } else {
                tracker.complete(jobId, null);
            }
        } catch (SearchIndexJobAbandonedException e) {
            log.warn(e.getMessage());
        } catch (RuntimeException e) {
            log.error("상품 검색 정합성 점검 실패: jobId={}", jobId, e);
            tracker.fail(jobId, reason(e, progress));
        }
    }

    private void count(String result, int amount) {
        meterRegistry.counter(CONSISTENCY_METRIC, "result", result).increment(amount);
    }

    // 실행자에서 등록된 작업을 시작. 시작 단계(상품 수 세기 · 시작 기록)의 DB 오류도 실패로 남김.
    // 안 그러면 QUEUED로 남아 정리 작업 전까지 다음 색인이 막힘
    private boolean start(Long jobId) {
        try {
            if (!tracker.start(jobId, worker, productRepository.count())) {
                log.warn("상품 검색 색인 작업 {}가 시작 전에 끝난 것으로 기록돼 실행하지 않음", jobId);
                return false;
            }
            return true;
        } catch (RuntimeException e) {
            log.error("상품 검색 색인 작업 시작 실패: jobId={}", jobId, e);
            tracker.fail(jobId, "시작하지 못함: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            return false;
        }
    }

    private void runRebuild(Long jobId) {
        if (!start(jobId)) {
            return;
        }
        JobProgress progress = tracker.progress(jobId, SearchIndexJobPhase.FILLING);
        try {
            RebuildResult result = indexService.rebuild(progress);
            tracker.complete(jobId, result.previousDeleted());
        } catch (SearchIndexJobAbandonedException e) {
            log.warn(e.getMessage());
        } catch (RuntimeException e) {
            log.error("상품 검색 무중단 재색인 실패: jobId={}", jobId, e);
            tracker.fail(jobId, reason(e, progress));
        }
    }

    // 채우던 중 멈춘 재색인의 새 인덱스 지우기. FILLING일 때만: 실행이 깨어나도 SWITCHING_ALIAS로 넘어가는 확인에서 멈춰 alias를 옮기지 않음.
    // SWITCHING_ALIAS부터는 실행이 깨어나 alias를 옮길 수 있어 지우지 않는다 (지우면 alias가 가리키는 인덱스가 사라짐)
    private void discardAbandonedIndex(SearchIndexJob job) {
        if (job.getType() != SearchIndexJobType.REBUILD || job.getNextIndex() == null
                || job.getPhase() != SearchIndexJobPhase.FILLING) {
            return;
        }
        try {
            if (!job.getNextIndex().equals(searchIndex.currentIndex())) {
                searchIndex.deleteIndex(job.getNextIndex());
                log.info("멈춘 재색인 작업 {}의 새 인덱스 {}를 지움", job.getId(), job.getNextIndex());
            }
        } catch (RuntimeException e) {
            log.warn("멈춘 재색인 작업 {}의 새 인덱스 {}를 지우지 못함 (다음 재색인 전에 직접 지워야 함)",
                    job.getId(), job.getNextIndex(), e);
        }
    }

    private static String reason(RuntimeException e, JobProgress progress) {
        String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        return message + afterSwitchNote(progress.phase(), progress.previousIndex(), progress.nextIndex());
    }

    // alias를 옮기는 중 · 옮긴 뒤 실패했으면 남아 있을 수 있는 인덱스를 알림
    private static String afterSwitchNote(SearchIndexJobPhase phase, String previous, String next) {
        if (phase == SearchIndexJobPhase.SWITCHING_ALIAS) {
            return " (alias를 옮기기 직전이라 새 인덱스 " + next + "를 지우지 않음. alias가 가리키는 쪽을 확인한 뒤 "
                    + previous + " · " + next + " 중 안 쓰는 인덱스를 직접 지움)";
        }
        if (phase == SearchIndexJobPhase.CATCHING_UP || phase == SearchIndexJobPhase.CLEANING_UP) {
            return " (alias는 이미 " + next + "로 옮김. 전체 색인을 다시 실행해 맞춘 뒤 옛 인덱스 " + previous
                    + "가 남아 있으면 직접 지움)";
        }
        return "";
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    private static String hostName() {
        String host = System.getenv("HOSTNAME");
        if (host != null && !host.isBlank()) {
            return host;
        }
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            return "unknown";
        }
    }
}
