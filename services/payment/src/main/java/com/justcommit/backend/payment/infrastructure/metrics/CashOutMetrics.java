package com.justcommit.backend.payment.infrastructure.metrics;

import com.justcommit.backend.payment.domain.CashOutStatus;
import com.justcommit.backend.payment.infrastructure.repository.CashOutRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.concurrent.atomic.AtomicLong;

// 인출 지표. 알림 기준은 docs/infra/observability.md 「알림 규칙」
// 건수와 신청 시각은 수집할 때마다 DB를 읽지 않도록 인출 복구 스케줄러가 실행마다 갱신한 값을 내보낸다.
// 나이는 알림 쿼리가 time()으로 계산한다 (갱신이 멈추거나 배치가 길어져도 나이는 계속 늘어나게)
// payment 파드가 여러 개면 파드마다 같은 DB를 읽어 내보낸다. 건수 알림은 max(), 신청 시각 알림은 가장 오래된 값을 보도록 min()으로 건다
@Slf4j
@Component
public class CashOutMetrics {

    // Prometheus: payment_cash_outs_review_required — 확인 필요(REVIEW_REQUIRED) 인출 건 수
    static final String REVIEW_REQUIRED = "payment.cash.outs.review.required";
    // Prometheus: payment_cash_outs_pending_oldest_requested_timestamp_seconds — 가장 오래된 PENDING 인출 건의 신청 시각, epoch 초 (없으면 0)
    static final String PENDING_OLDEST_REQUESTED = "payment.cash.outs.pending.oldest.requested.timestamp";
    // Prometheus: payment_bank_unauthorized_total — 은행이 401(UNAUTHORIZED)로 답한 횟수
    static final String BANK_UNAUTHORIZED = "payment.bank.unauthorized";

    private final CashOutRepository cashOutRepository;
    private final Clock clock;
    private final AtomicLong reviewRequired = new AtomicLong();
    private final AtomicLong pendingOldestRequestedEpochSeconds = new AtomicLong();
    private final Counter bankUnauthorized;

    public CashOutMetrics(CashOutRepository cashOutRepository, MeterRegistry meterRegistry, Clock clock) {
        this.cashOutRepository = cashOutRepository;
        this.clock = clock;
        Gauge.builder(REVIEW_REQUIRED, reviewRequired, AtomicLong::get)
                .description("사람이 확인해야 하는 인출 건 수")
                .register(meterRegistry);
        Gauge.builder(PENDING_OLDEST_REQUESTED, pendingOldestRequestedEpochSeconds, AtomicLong::get)
                .baseUnit("seconds")
                .description("가장 오래된 결과 불명(PENDING) 인출 건의 신청 시각(epoch 초). 없으면 0")
                .register(meterRegistry);
        this.bankUnauthorized = Counter.builder(BANK_UNAUTHORIZED)
                .description("은행 인증 실패(401) 응답 수. API 키 설정 확인 필요")
                .register(meterRegistry);
    }

    public void bankUnauthorized() {
        bankUnauthorized.increment();
    }

    // 실패해도 이전 값을 유지하고 다음 주기에 다시 센다. 지표 때문에 스케줄러가 멈추지 않게 예외를 밖으로 내지 않는다
    public void refresh() {
        try {
            reviewRequired.set(cashOutRepository.countByStatus(CashOutStatus.REVIEW_REQUIRED));
            // requested_at은 같은 Clock으로 쓰므로 그 시간대로 epoch 초를 만든다
            pendingOldestRequestedEpochSeconds.set(cashOutRepository.findOldestPendingRequestedAt()
                    .map(requestedAt -> requestedAt.atZone(clock.getZone()).toEpochSecond())
                    .orElse(0L));
        } catch (RuntimeException e) {
            log.warn("인출 지표 갱신 실패, 이전 값 유지", e);
        }
    }
}
