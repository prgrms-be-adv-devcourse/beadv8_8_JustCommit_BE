package com.justcommit.backend.settlement.application.sellerorderreconciliation;

import com.justcommit.backend.settlement.domain.reconciliation.SellerOrderMismatchType;
import com.justcommit.backend.settlement.infrastructure.repository.SellerOrderReconciliationMismatchRepository;
import com.justcommit.backend.settlement.infrastructure.repository.SettlementRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SellerOrderMismatchRecorderTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 11, 30, 9, 50);

    private final SettlementRepository settlementRepository = mock(SettlementRepository.class);
    private final SellerOrderReconciliationMismatchRepository mismatchRepository =
            mock(SellerOrderReconciliationMismatchRepository.class);
    private final SellerOrderMismatchRecorder recorder =
            new SellerOrderMismatchRecorder(settlementRepository, mismatchRepository);

    @Test
    @DisplayName("MISSING_SETTLEMENT는 기록 직전에 다시 찾아 그사이 정산이 생긴 판매자 주문은 기록하지 않는다")
    void skipsMissingSettledSince() {
        DetectedSellerOrderMismatch settledSince = mismatch(1L, SellerOrderMismatchType.MISSING_SETTLEMENT);
        DetectedSellerOrderMismatch stillMissing = mismatch(2L, SellerOrderMismatchType.MISSING_SETTLEMENT);
        DetectedSellerOrderMismatch orphan = mismatch(3L, SellerOrderMismatchType.ORPHAN_SETTLEMENT);
        when(settlementRepository.findExistingSellerOrderIds(List.of(1L, 2L))).thenReturn(List.of(1L));
        when(mismatchRepository.insertIfAbsent(any(), eq(NOW))).thenReturn(true);

        SellerOrderMismatchRecorder.RecordOutcome outcome =
                recorder.record(List.of(settledSince, stillMissing, orphan), NOW);

        assertThat(outcome).isEqualTo(new SellerOrderMismatchRecorder.RecordOutcome(2, 0, 1));
        verify(mismatchRepository, never()).insertIfAbsent(settledSince, NOW);
        verify(mismatchRepository).insertIfAbsent(stillMissing, NOW);
        verify(mismatchRepository).insertIfAbsent(orphan, NOW);
    }

    @Test
    @DisplayName("같은 미해결 행이 이미 있으면 alreadyRecorded로 센다. MISSING이 없으면 다시 찾지 않는다")
    void countsAlreadyRecorded() {
        DetectedSellerOrderMismatch mismatch = mismatch(1L, SellerOrderMismatchType.SETTLEMENT_MISMATCH);
        when(mismatchRepository.insertIfAbsent(mismatch, NOW)).thenReturn(false);

        assertThat(recorder.record(List.of(mismatch), NOW))
                .isEqualTo(new SellerOrderMismatchRecorder.RecordOutcome(0, 1, 0));
        verifyNoInteractions(settlementRepository);
    }

    @Test
    @DisplayName("찾은 불일치가 없으면 아무것도 읽거나 쓰지 않는다")
    void nothingToRecord() {
        assertThat(recorder.record(List.of(), NOW)).isEqualTo(new SellerOrderMismatchRecorder.RecordOutcome(0, 0, 0));
        verifyNoInteractions(settlementRepository, mismatchRepository);
    }

    private static DetectedSellerOrderMismatch mismatch(long sellerOrderId, SellerOrderMismatchType type) {
        return new DetectedSellerOrderMismatch(sellerOrderId, type, "expected", "actual");
    }
}
