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
    @DisplayName("MISSING_SETTLEMENT는 정산이 없을 때만 넣는 쿼리로, 다른 유형은 미해결 중복만 막는 쿼리로 저장한다")
    void routesByType() {
        DetectedSellerOrderMismatch missing = mismatch(1L, SellerOrderMismatchType.MISSING_SETTLEMENT);
        DetectedSellerOrderMismatch different = mismatch(2L, SellerOrderMismatchType.SETTLEMENT_MISMATCH);
        DetectedSellerOrderMismatch orphan = mismatch(3L, SellerOrderMismatchType.ORPHAN_SETTLEMENT);
        when(mismatchRepository.insertMissingIfNoSettlement(missing, NOW)).thenReturn(true);
        when(mismatchRepository.insertIfAbsent(any(), any())).thenReturn(true);

        assertThat(recorder.record(List.of(missing, different, orphan), NOW))
                .isEqualTo(new SellerOrderMismatchRecorder.RecordOutcome(3, 0, 0));
        verify(mismatchRepository, never()).insertIfAbsent(missing, NOW);
        verify(mismatchRepository).insertIfAbsent(different, NOW);
        verify(mismatchRepository).insertIfAbsent(orphan, NOW);
        verifyNoInteractions(settlementRepository);
    }

    @Test
    @DisplayName("MISSING_SETTLEMENT를 넣지 못했을 때 정산이 생겼으면 recheckSkipped, 아니면 같은 미해결 행이라 alreadyRecorded")
    void classifiesSkippedMissing() {
        DetectedSellerOrderMismatch settledSince = mismatch(1L, SellerOrderMismatchType.MISSING_SETTLEMENT);
        DetectedSellerOrderMismatch alreadyRecorded = mismatch(2L, SellerOrderMismatchType.MISSING_SETTLEMENT);
        when(mismatchRepository.insertMissingIfNoSettlement(any(), any())).thenReturn(false);
        when(settlementRepository.existsBySellerOrderId(1L)).thenReturn(true);
        when(settlementRepository.existsBySellerOrderId(2L)).thenReturn(false);

        assertThat(recorder.record(List.of(settledSince, alreadyRecorded), NOW))
                .isEqualTo(new SellerOrderMismatchRecorder.RecordOutcome(0, 1, 1));
    }

    @Test
    @DisplayName("MISSING이 아닌 유형이 이미 기록돼 있으면 정산을 다시 읽지 않고 alreadyRecorded")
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
