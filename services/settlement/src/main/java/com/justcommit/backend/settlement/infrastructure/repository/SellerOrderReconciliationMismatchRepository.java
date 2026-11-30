package com.justcommit.backend.settlement.infrastructure.repository;

import com.justcommit.backend.settlement.application.sellerorderreconciliation.DetectedSellerOrderMismatch;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.LocalDateTime;

// 판매자 주문 대사 불일치 기록 (seller_order_reconciliation_mismatch, V10).
// 미해결 행에만 걸린 부분 유니크 인덱스로 같은 불일치를 한 행만 남긴다. 해결(resolved_at)은 운영자가 SQL로 채운다
@Repository
@RequiredArgsConstructor
public class SellerOrderReconciliationMismatchRepository {

    private final JdbcTemplate jdbcTemplate;

    // 같은 판매자 주문, 같은 유형의 미해결 행이 이미 있으면 기록하지 않고 false
    public boolean insertIfAbsent(DetectedSellerOrderMismatch mismatch, LocalDateTime detectedAt) {
        int inserted = jdbcTemplate.update("""
                INSERT INTO seller_order_reconciliation_mismatch
                       (seller_order_id, mismatch_type, expected, actual, detected_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (seller_order_id, mismatch_type) WHERE resolved_at IS NULL DO NOTHING
                """,
                mismatch.sellerOrderId(), mismatch.type().name(), mismatch.expected(), mismatch.actual(),
                Timestamp.valueOf(detectedAt));
        return inserted == 1;
    }

    public long countUnresolved() {
        Long count = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM seller_order_reconciliation_mismatch WHERE resolved_at IS NULL", Long.class);
        return count == null ? 0 : count;
    }
}
