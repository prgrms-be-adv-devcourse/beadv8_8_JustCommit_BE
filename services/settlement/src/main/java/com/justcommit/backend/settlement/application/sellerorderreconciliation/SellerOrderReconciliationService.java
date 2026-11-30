package com.justcommit.backend.settlement.application.sellerorderreconciliation;

import com.justcommit.backend.settlement.client.market.SettlementTarget;
import com.justcommit.backend.settlement.client.market.SettlementTargetClient;
import com.justcommit.backend.settlement.domain.reconciliation.ReconciliationRunResult;
import com.justcommit.backend.settlement.infrastructure.metrics.SellerOrderReconciliationMetrics;
import com.justcommit.backend.settlement.infrastructure.repository.SellerOrderReconciliationRunRepository;
import com.justcommit.backend.settlement.infrastructure.repository.SettlementRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

// 판매자 주문 대사 (docs/flows/confirm-settlement.md 「판매자 주문 대사」).
// market의 종료된 판매자 주문과 settlement의 정산을 sellerOrderId로 비교해 불일치를 기록한다.
// 돈을 움직이거나 정산을 만들지 않고 찾기만 한다.
//   1. 기간 [from, 실행 시각 - grace)를 정한다. 최근 grace 안에 끝난 판매자 주문은 다음 회차가 본다.
//      from은 실행 시각 - lookback과 마지막 성공 회차의 조회 상한(window_to) 중 이른 쪽이다.
//      회차가 실패하거나 빠져도 마지막 성공 회차가 본 곳부터 이어서 보므로 빠지는 구간이 없다
//   2. 트랜잭션 밖에서 market 정산 대상을 커서로 끝까지 읽는다. 한 페이지라도 실패하거나 응답이 틀리면(validate)
//      비교할 수 없으므로 이번 회차는 아무것도 기록하지 않고 FAILED로 끝낸다
//   3. 짧은 읽기 전용 트랜잭션으로 market 응답의 정산(기간 조건 없음)과 고아 후보(종료 시각이 같은 기간 안)를 읽는다
//   4. 판정기로 비교하고, 짧은 트랜잭션 하나로 불일치를 기록한다
//   5. 실행 결과를 seller_order_reconciliation_run에 남기고 지표를 올린다
//      SUCCEEDED: 비교와 기록을 마침 (대상 0건 포함), FAILED: market 조회 실패 또는 정산 조회, 기록 중 예외
// 예외를 밖으로 던지지 않고 결과(FAILED)로 돌려준다
@Slf4j
@Service
public class SellerOrderReconciliationService {

    // market 응답 판매자 주문들의 정산을 IN 조건으로 읽는 묶음 크기
    static final int SETTLEMENT_QUERY_CHUNK = 500;

    private final SettlementTargetClient targetClient;
    private final SettlementRepository settlementRepository;
    private final SellerOrderMismatchRecorder recorder;
    private final SellerOrderReconciliationRunRepository runRepository;
    private final SellerOrderReconciliationMetrics metrics;
    private final SellerOrderReconciliationProperties properties;
    private final Clock clock;
    private final TransactionTemplate readOnlyTransaction;

    public SellerOrderReconciliationService(SettlementTargetClient targetClient,
                                            SettlementRepository settlementRepository,
                                            SellerOrderMismatchRecorder recorder,
                                            SellerOrderReconciliationRunRepository runRepository,
                                            SellerOrderReconciliationMetrics metrics,
                                            SellerOrderReconciliationProperties properties,
                                            Clock clock,
                                            PlatformTransactionManager transactionManager) {
        this.targetClient = targetClient;
        this.settlementRepository = settlementRepository;
        this.recorder = recorder;
        this.runRepository = runRepository;
        this.metrics = metrics;
        this.properties = properties;
        this.clock = clock;
        this.readOnlyTransaction = new TransactionTemplate(transactionManager);
        this.readOnlyTransaction.setReadOnly(true);
    }

    public ReconciliationRunResult reconcile() {
        long startNanos = System.nanoTime();
        // DB(timestamp(6))와 같은 마이크로초로 잘라 market 조회와 고아 후보 조회의 경계를 똑같이 둔다
        LocalDateTime startedAt = LocalDateTime.now(clock).truncatedTo(ChronoUnit.MICROS);
        LocalDateTime to = startedAt.minus(properties.grace());
        LocalDateTime from = null;
        Counts counts = new Counts();
        ReconciliationRunResult result;
        try {
            from = windowFrom(startedAt);
            Map<Long, SettlementTarget> targets = fetchTargets(from, to);
            if (targets == null) {
                counts.failedPages = 1;
                metrics.pageFailed();
                result = ReconciliationRunResult.FAILED;
            } else {
                counts.targets = targets.size();
                compareAndRecord(targets, from, to, counts);
                result = ReconciliationRunResult.SUCCEEDED;
            }
        } catch (RuntimeException e) {
            result = ReconciliationRunResult.FAILED;
            log.atError()
                    .setCause(e)
                    .addKeyValue("targetCount", counts.targets)
                    .log("판매자 주문 대사 실행이 실패했습니다.");
        }

        LocalDateTime finishedAt = LocalDateTime.now(clock);
        saveRun(startedAt, finishedAt, result, from, to, counts);
        metrics.runFinished(result, Duration.ofNanos(System.nanoTime() - startNanos));
        log.atInfo()
                .addKeyValue("result", result)
                .addKeyValue("from", from)
                .addKeyValue("to", to)
                .addKeyValue("targetCount", counts.targets)
                .addKeyValue("mismatchCount", counts.mismatches)
                .addKeyValue("newMismatchCount", counts.inserted)
                .addKeyValue("alreadyRecordedCount", counts.alreadyRecorded)
                .addKeyValue("recheckSkippedCount", counts.recheckSkipped)
                .addKeyValue("failedPageCount", counts.failedPages)
                .log("판매자 주문 대사를 마쳤습니다.");
        return result;
    }

    // 기본은 실행 시각 - lookback. 마지막 성공 회차의 조회 상한이 그보다 이르면(사이 회차가 실패하거나 빠짐) 거기부터 본다.
    // 성공 이력이 없으면(배포 직후) 실행 시각 - lookback
    private LocalDateTime windowFrom(LocalDateTime startedAt) {
        LocalDateTime defaultFrom = startedAt.minus(properties.lookback());
        return runRepository.findLastSucceededWindowTo()
                .filter(lastTo -> lastTo.isBefore(defaultFrom))
                .orElse(defaultFrom);
    }

    private void compareAndRecord(Map<Long, SettlementTarget> targets, LocalDateTime from, LocalDateTime to,
                                  Counts counts) {
        Snapshot snapshot = Objects.requireNonNull(
                readOnlyTransaction.execute(status -> readSettlements(targets, from, to)));
        List<DetectedSellerOrderMismatch> found = SellerOrderSettlementReconciler.reconcile(
                targets.values(), snapshot.bySellerOrderId(), snapshot.closedInWindow());
        counts.mismatches = found.size();

        SellerOrderMismatchRecorder.RecordOutcome outcome = recorder.record(found, LocalDateTime.now(clock));
        counts.inserted = outcome.inserted();
        counts.alreadyRecorded = outcome.alreadyRecorded();
        counts.recheckSkipped = outcome.recheckSkipped();
    }

    private Snapshot readSettlements(Map<Long, SettlementTarget> targets, LocalDateTime from, LocalDateTime to) {
        List<Long> ids = new ArrayList<>(targets.keySet());
        Map<Long, SellerOrderSettlement> bySellerOrderId = new HashMap<>();
        for (int start = 0; start < ids.size(); start += SETTLEMENT_QUERY_CHUNK) {
            List<Long> chunk = ids.subList(start, Math.min(start + SETTLEMENT_QUERY_CHUNK, ids.size()));
            settlementRepository.findSellerOrderSettlements(chunk)
                    .forEach(settlement -> bySellerOrderId.put(settlement.sellerOrderId(), settlement));
        }
        return new Snapshot(bySellerOrderId, settlementRepository.findSellerOrderSettlementsClosedBetween(from, to));
    }

    // market 정산 대상 전부 (sellerOrderId 순서 유지). 한 페이지라도 실패하거나 응답이 틀리면 null
    private Map<Long, SettlementTarget> fetchTargets(LocalDateTime from, LocalDateTime to) {
        Map<Long, SettlementTarget> targets = new LinkedHashMap<>();
        Set<String> seenCursors = new HashSet<>();
        String cursor = null;
        int page = 0;
        do {
            page++;
            SettlementTargetClient.Page result;
            try {
                result = targetClient.findPage(from, to, cursor, properties.pageSize());
            } catch (RuntimeException e) {
                log.atWarn()
                        .setCause(e)
                        .addKeyValue("page", page)
                        .addKeyValue("fetchedCount", targets.size())
                        .log("market 정산 대상 조회가 실패해 이번 판매자 주문 대사는 기록하지 않습니다.");
                return null;
            }
            String invalid = validate(result, targets);
            if (invalid != null) {
                log.atWarn()
                        .addKeyValue("page", page)
                        .addKeyValue("fetchedCount", targets.size())
                        .addKeyValue("reason", invalid)
                        .log("market 정산 대상 응답이 맞지 않아 이번 판매자 주문 대사는 기록하지 않습니다.");
                return null;
            }
            result.items().forEach(item -> targets.put(item.sellerOrderId(), item));
            cursor = result.nextCursor();
            // 같은 cursor가 다시 오면 끝나지 않으므로 응답 오류로 본다
            if (cursor != null && !seenCursors.add(cursor)) {
                log.atWarn()
                        .addKeyValue("page", page)
                        .addKeyValue("cursor", cursor)
                        .log("market 정산 대상 응답의 nextCursor가 반복돼 이번 판매자 주문 대사는 기록하지 않습니다.");
                return null;
            }
        } while (cursor != null);
        return targets;
    }

    // 응답이 틀리면 비교하지 않는다. 틀린 응답을 비교하면 정산이 맞아도 불일치로 쌓이므로
    //   sellerOrderId가 없거나 앞 페이지와 겹침: 커서가 어긋나 행이 빠지거나 겹침
    //   type, 금액, confirmedAt이 없음: market이 늘 채우는 값이 빠진 응답 오류 (데이터 불일치가 아님)
    // 모르는 type 값은 여기서 막지 않고 판정기가 SETTLEMENT_MISMATCH로 남긴다 (값이 왔는데 정산과 다른 것)
    private static String validate(SettlementTargetClient.Page page, Map<Long, SettlementTarget> fetched) {
        if (page == null || page.items() == null) {
            return "items 없음";
        }
        Set<Long> inPage = new HashSet<>();
        for (SettlementTarget item : page.items()) {
            if (item == null || item.sellerOrderId() == null) {
                return "sellerOrderId 없음";
            }
            if (fetched.containsKey(item.sellerOrderId()) || !inPage.add(item.sellerOrderId())) {
                return "sellerOrderId 중복: " + item.sellerOrderId();
            }
            String missing = missingField(item);
            if (missing != null) {
                return missing + " 없음: sellerOrderId=" + item.sellerOrderId();
            }
        }
        return null;
    }

    private static String missingField(SettlementTarget item) {
        if (item.type() == null) {
            return "type";
        }
        if (item.saleAmount() == null) {
            return "saleAmount";
        }
        if (item.shippingFee() == null) {
            return "shippingFee";
        }
        if (item.sellerBurdenAmount() == null) {
            return "sellerBurdenAmount";
        }
        if (item.confirmedAt() == null) {
            return "confirmedAt";
        }
        return null;
    }

    // 이력을 못 남기면 마지막 성공 시각이 오르지 않아 미실행 알림으로 드러난다.
    // from은 기간을 정하기 전에 실패하면 null
    private void saveRun(LocalDateTime startedAt, LocalDateTime finishedAt, ReconciliationRunResult result,
                         LocalDateTime from, LocalDateTime to, Counts counts) {
        try {
            runRepository.insert(startedAt, finishedAt, result, from, to, counts.targets, counts.mismatches,
                    counts.failedPages);
        } catch (RuntimeException e) {
            log.atError()
                    .setCause(e)
                    .addKeyValue("result", result)
                    .log("판매자 주문 대사 실행 이력을 저장하지 못했습니다.");
        }
    }

    private record Snapshot(Map<Long, SellerOrderSettlement> bySellerOrderId,
                            List<SellerOrderSettlement> closedInWindow) {
    }

    private static final class Counts {
        int targets;
        int mismatches;
        int inserted;
        int alreadyRecorded;
        int recheckSkipped;
        int failedPages;
    }
}
