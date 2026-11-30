package com.justcommit.backend.settlement.infrastructure.metrics;

import com.justcommit.backend.settlement.domain.reconciliation.ReconciliationRunResult;
import com.justcommit.backend.settlement.infrastructure.repository.SellerOrderReconciliationMismatchRepository;
import com.justcommit.backend.settlement.infrastructure.repository.SellerOrderReconciliationRunRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

// 수집할 때마다 DB에서 읽는 두 Gauge와 실행 결과 Counter
class SellerOrderReconciliationMetricsTest {

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    private final SellerOrderReconciliationMismatchRepository mismatchRepository =
            mock(SellerOrderReconciliationMismatchRepository.class);
    private final SellerOrderReconciliationRunRepository runRepository =
            mock(SellerOrderReconciliationRunRepository.class);
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final SellerOrderReconciliationMetrics metrics = new SellerOrderReconciliationMetrics(
            mismatchRepository, runRepository, Clock.fixed(Instant.EPOCH, SEOUL), registry);

    @Test
    @DisplayName("미해결 불일치 수와 마지막 성공 시각(epoch 초)을 DB에서 읽는다")
    void readsFromDb() {
        LocalDateTime finishedAt = LocalDateTime.of(2026, 11, 30, 9, 50, 5);
        when(mismatchRepository.countUnresolved()).thenReturn(2L);
        when(runRepository.findLastSuccessOrBaselineAt()).thenReturn(Optional.of(finishedAt));

        assertThat(metrics.unresolvedMismatches()).isEqualTo(2.0);
        assertThat(metrics.lastSuccessEpochSeconds()).isEqualTo(finishedAt.atZone(SEOUL).toEpochSecond());
    }

    @Test
    @DisplayName("성공 행도 기준 행도 없거나 DB를 못 읽으면 NaN")
    void nanWhenNoRowOrDbFailure() {
        when(runRepository.findLastSuccessOrBaselineAt()).thenReturn(Optional.empty());
        when(mismatchRepository.countUnresolved()).thenThrow(new IllegalStateException("DB 연결 실패"));

        assertThat(metrics.lastSuccessEpochSeconds()).isNaN();
        assertThat(metrics.unresolvedMismatches()).isNaN();
    }

    @Test
    @DisplayName("실행 결과 Counter는 succeeded, failed만 미리 등록한다 (PARTIAL 없음)")
    void registersRunResults() {
        metrics.runFinished(ReconciliationRunResult.FAILED, Duration.ofSeconds(1));

        assertThat(registry.get("seller.order.reconciliation.runs").tag("result", "failed").counter().count())
                .isEqualTo(1.0);
        assertThat(registry.get("seller.order.reconciliation.runs").tag("result", "succeeded").counter().count())
                .isZero();
        assertThat(registry.find("seller.order.reconciliation.runs").tag("result", "partial").counter()).isNull();
    }

    @ParameterizedTest
    @EnumSource(value = ReconciliationRunResult.class, names = {"PARTIAL", "BASELINE"})
    @DisplayName("판매자 주문 대사가 내지 않는 결과는 거절한다")
    void rejectsOtherResults(ReconciliationRunResult result) {
        assertThatThrownBy(() -> metrics.runFinished(result, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
