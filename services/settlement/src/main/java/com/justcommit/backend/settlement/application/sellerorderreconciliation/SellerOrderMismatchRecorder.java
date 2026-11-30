package com.justcommit.backend.settlement.application.sellerorderreconciliation;

import com.justcommit.backend.settlement.domain.reconciliation.SellerOrderMismatchType;
import com.justcommit.backend.settlement.infrastructure.repository.SellerOrderReconciliationMismatchRepository;
import com.justcommit.backend.settlement.infrastructure.repository.SettlementRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

// 판매자 주문 대사가 찾은 불일치를 짧은 트랜잭션 하나로 기록한다
@Slf4j
@Component
@RequiredArgsConstructor
public class SellerOrderMismatchRecorder {

    private final SettlementRepository settlementRepository;
    private final SellerOrderReconciliationMismatchRepository mismatchRepository;

    // MISSING_SETTLEMENT는 기록 직전에 정산을 다시 찾아, 대사 도중 늦게 온 이벤트로 정산이 생긴 판매자 주문은 기록하지 않는다
    // (오탐 방지). 다른 유형은 이미 있는 정산의 값을 비교한 것이고 정산 금액은 만든 뒤 바뀌지 않아 다시 읽지 않는다
    @Transactional
    public RecordOutcome record(List<DetectedSellerOrderMismatch> mismatches, LocalDateTime detectedAt) {
        if (mismatches.isEmpty()) {
            return RecordOutcome.NONE;
        }
        List<Long> missingIds = mismatches.stream()
                .filter(mismatch -> mismatch.type() == SellerOrderMismatchType.MISSING_SETTLEMENT)
                .map(DetectedSellerOrderMismatch::sellerOrderId)
                .toList();
        Set<Long> settledSince = missingIds.isEmpty()
                ? Set.of()
                : new HashSet<>(settlementRepository.findExistingSellerOrderIds(missingIds));

        int inserted = 0;
        int alreadyRecorded = 0;
        int recheckSkipped = 0;
        for (DetectedSellerOrderMismatch mismatch : mismatches) {
            if (mismatch.type() == SellerOrderMismatchType.MISSING_SETTLEMENT
                    && settledSince.contains(mismatch.sellerOrderId())) {
                recheckSkipped++;
                continue;
            }
            if (mismatchRepository.insertIfAbsent(mismatch, detectedAt)) {
                inserted++;
                // sellerId는 남기지 않는다. 금액은 요약(expected, actual)에만 있다
                log.atError()
                        .addKeyValue("sellerOrderId", mismatch.sellerOrderId())
                        .addKeyValue("mismatchType", mismatch.type())
                        .addKeyValue("expected", mismatch.expected())
                        .addKeyValue("actual", mismatch.actual())
                        .log("판매자 주문 대사 불일치를 찾았습니다.");
            } else {
                alreadyRecorded++;
            }
        }
        return new RecordOutcome(inserted, alreadyRecorded, recheckSkipped);
    }

    // inserted: 새로 기록, alreadyRecorded: 같은 미해결 행이 있어 건너뜀, recheckSkipped: 다시 찾아 보니 정산이 생김
    public record RecordOutcome(int inserted, int alreadyRecorded, int recheckSkipped) {
        static final RecordOutcome NONE = new RecordOutcome(0, 0, 0);
    }
}
