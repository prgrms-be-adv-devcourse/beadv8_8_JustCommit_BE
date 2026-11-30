package com.justcommit.backend.settlement.infrastructure.metrics;

import com.justcommit.backend.settlement.domain.reconciliation.ReconciliationRunResult;
import com.justcommit.backend.settlement.infrastructure.repository.SellerOrderReconciliationMismatchRepository;
import com.justcommit.backend.settlement.infrastructure.repository.SellerOrderReconciliationRunRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.DoubleSupplier;

// 판매자 주문 대사 지표 (docs/infra/observability.md 「알림 규칙」). 정산 대사 지표와 같은 형식
//   seller_order_reconciliation_mismatches                    미해결 판매자 주문 대사 불일치 수 (수집할 때마다 DB에서 셈)
//   seller_order_reconciliation_last_success_timestamp_seconds 마지막 SUCCEEDED 실행이 끝난 시각, 성공 이력이 없으면
//                                                              배포 시각(BASELINE 행) (수집할 때마다 DB에서 읽음)
//   seller_order_reconciliation_runs_total{result}             실행 결과별 횟수 (succeeded, failed. PARTIAL은 없음)
//   seller_order_reconciliation_failed_pages_total             실패한 market 조회 페이지 수
//   seller_order_reconciliation_duration_seconds               실행 시간
// 두 Gauge는 메모리가 아니라 DB에서 읽는다. EC2를 매일 새로 켜도 값이 0으로 돌아가 알림이 거짓으로 울리지 않게
@Slf4j
@Component
public class SellerOrderReconciliationMetrics {

    static final String MISMATCHES = "seller.order.reconciliation.mismatches";
    static final String LAST_SUCCESS = "seller.order.reconciliation.last.success.timestamp";
    static final String RUNS = "seller.order.reconciliation.runs";
    static final String FAILED_PAGES = "seller.order.reconciliation.failed.pages";
    static final String DURATION = "seller.order.reconciliation.duration";

    // 판매자 주문 대사가 내는 실행 결과. market 조회가 실패하면 회차 전체를 기록하지 않아 PARTIAL은 없다
    static final List<ReconciliationRunResult> RUN_RESULTS =
            List.of(ReconciliationRunResult.SUCCEEDED, ReconciliationRunResult.FAILED);

    private final SellerOrderReconciliationMismatchRepository mismatchRepository;
    private final SellerOrderReconciliationRunRepository runRepository;
    private final Clock clock;
    private final Map<ReconciliationRunResult, Counter> runs = new EnumMap<>(ReconciliationRunResult.class);
    private final Counter failedPages;
    private final Timer duration;

    public SellerOrderReconciliationMetrics(SellerOrderReconciliationMismatchRepository mismatchRepository,
                                            SellerOrderReconciliationRunRepository runRepository,
                                            Clock clock, MeterRegistry registry) {
        this.mismatchRepository = mismatchRepository;
        this.runRepository = runRepository;
        this.clock = clock;
        Gauge.builder(MISMATCHES, this, SellerOrderReconciliationMetrics::unresolvedMismatches)
                .description("해결하지 않은 판매자 주문 대사 불일치 수")
                .register(registry);
        Gauge.builder(LAST_SUCCESS, this, SellerOrderReconciliationMetrics::lastSuccessEpochSeconds)
                .description("마지막으로 성공(SUCCEEDED)한 판매자 주문 대사가 끝난 시각")
                .baseUnit("seconds")
                .register(registry);
        // 결과마다 미리 등록해 두어 첫 실패도 increase()로 잡힌다
        for (ReconciliationRunResult result : RUN_RESULTS) {
            runs.put(result, Counter.builder(RUNS)
                    .description("판매자 주문 대사 실행 결과별 횟수")
                    .tag("result", result.name().toLowerCase(Locale.ROOT))
                    .register(registry));
        }
        this.failedPages = Counter.builder(FAILED_PAGES)
                .description("market 정산 대상 조회가 실패한 페이지 수")
                .register(registry);
        this.duration = Timer.builder(DURATION)
                .description("판매자 주문 대사 실행 시간")
                .register(registry);
    }

    public void pageFailed() {
        failedPages.increment();
    }

    public void runFinished(ReconciliationRunResult result, Duration elapsed) {
        Counter counter = runs.get(result);
        if (counter == null) {
            throw new IllegalArgumentException("판매자 주문 대사 실행 결과가 아닙니다: " + result);
        }
        counter.increment();
        duration.record(elapsed);
    }

    double unresolvedMismatches() {
        return read("미해결 판매자 주문 대사 불일치 수", mismatchRepository::countUnresolved);
    }

    // 성공 이력이 없으면 배포 시각(BASELINE)을 내보내, 배포 뒤 25시간 안에 한 번도 성공하지 못하면 미실행 알림이 울린다.
    // 기준 행도 없거나 DB를 못 읽으면 NaN (값 없음). 0이면 미실행 알림이 바로 울리므로 쓰지 않는다
    double lastSuccessEpochSeconds() {
        return read("마지막 판매자 주문 대사 성공 시각", () -> runRepository.findLastSuccessOrBaselineAt()
                .map(finishedAt -> (double) finishedAt.atZone(clock.getZone()).toEpochSecond())
                .orElse(Double.NaN));
    }

    // DB를 못 읽으면 0이 아니라 NaN으로 둬서 알림이 거짓으로 꺼지지 않게 한다
    private double read(String what, DoubleSupplier query) {
        try {
            return query.getAsDouble();
        } catch (RuntimeException e) {
            log.warn("{}를 읽지 못함: {}", what, e.getMessage());
            return Double.NaN;
        }
    }
}
