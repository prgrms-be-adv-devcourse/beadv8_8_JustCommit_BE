package com.justcommit.backend.payment.infrastructure.metrics;

import com.justcommit.backend.payment.domain.CashOutStatus;
import com.justcommit.backend.payment.infrastructure.repository.CashOutRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

class CashOutMetricsTest {

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    private final CashOutRepository cashOutRepository = mock(CashOutRepository.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private CashOutMetrics metrics;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-02T01:00:00Z"), SEOUL);
        metrics = new CashOutMetrics(cashOutRepository, registry, clock);
    }

    @Test
    @DisplayName("가장 오래된 PENDING 인출의 신청 시각을 Clock 시간대 기준 epoch 초로 내보낸다")
    void exportsOldestPendingRequestedAtAsEpochSeconds() {
        LocalDateTime requestedAt = LocalDateTime.of(2026, 12, 2, 9, 30, 15);
        given(cashOutRepository.countByStatus(CashOutStatus.REVIEW_REQUIRED)).willReturn(2L);
        given(cashOutRepository.findOldestPendingRequestedAt()).willReturn(Optional.of(requestedAt));

        metrics.refresh();

        assertThat(oldestRequested()).isEqualTo(Instant.parse("2026-12-02T00:30:15Z").getEpochSecond());
        assertThat(registry.get(CashOutMetrics.REVIEW_REQUIRED).gauge().value()).isEqualTo(2);
    }

    @Test
    @DisplayName("PENDING 인출이 없으면 신청 시각을 0으로 내보낸다")
    void exportsZeroWhenNoPending() {
        given(cashOutRepository.findOldestPendingRequestedAt()).willReturn(Optional.empty());

        metrics.refresh();

        assertThat(oldestRequested()).isZero();
    }

    @Test
    @DisplayName("갱신 중 조회가 실패하면 이전 값을 유지한다")
    void keepsPreviousValueOnFailure() {
        LocalDateTime requestedAt = LocalDateTime.of(2026, 12, 2, 9, 30, 15);
        given(cashOutRepository.findOldestPendingRequestedAt()).willReturn(Optional.of(requestedAt));
        metrics.refresh();
        double before = oldestRequested();

        given(cashOutRepository.findOldestPendingRequestedAt()).willThrow(new IllegalStateException("DB 오류"));
        metrics.refresh();

        assertThat(oldestRequested()).isEqualTo(before);
    }

    private double oldestRequested() {
        return registry.get(CashOutMetrics.PENDING_OLDEST_REQUESTED).gauge().value();
    }
}
