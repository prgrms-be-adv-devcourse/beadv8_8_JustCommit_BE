package com.justcommit.backend.settlement.infrastructure.repository;

import com.justcommit.backend.settlement.domain.reconciliation.ReconciliationRunResult;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.Optional;

// 판매자 주문 대사 실행 이력 (seller_order_reconciliation_run, V11). 마지막 성공 시각을 재시작 뒤에도 읽으려고 DB에 둔다.
// result = 'BASELINE' 행은 실행이 아니라 배포 시각 기준 행이다. 실행 통계를 낼 때는 빼고 읽는다.
// market 조회가 실패하면 회차 전체를 기록하지 않으므로 결과는 SUCCEEDED, FAILED뿐이다 (PARTIAL 없음)
@Repository
@RequiredArgsConstructor
public class SellerOrderReconciliationRunRepository {

    private final JdbcTemplate jdbcTemplate;

    // windowFrom, windowTo: 이 회차의 조회 기간 [from, to). from은 기간을 정하기 전에 실패하면 null
    public void insert(LocalDateTime startedAt, LocalDateTime finishedAt, ReconciliationRunResult result,
                       LocalDateTime windowFrom, LocalDateTime windowTo,
                       int targetCount, int mismatchCount, int failedPageCount) {
        if (result != ReconciliationRunResult.SUCCEEDED && result != ReconciliationRunResult.FAILED) {
            throw new IllegalArgumentException("판매자 주문 대사 실행 결과는 SUCCEEDED, FAILED만 기록합니다: " + result);
        }
        jdbcTemplate.update("""
                INSERT INTO seller_order_reconciliation_run
                       (started_at, finished_at, result, window_from, window_to,
                        target_count, mismatch_count, failed_page_count)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                Timestamp.valueOf(startedAt), Timestamp.valueOf(finishedAt), result.name(),
                windowFrom == null ? null : Timestamp.valueOf(windowFrom),
                windowTo == null ? null : Timestamp.valueOf(windowTo),
                targetCount, mismatchCount, failedPageCount);
    }

    // 다음 회차의 조회 시작 후보: 마지막 SUCCEEDED 회차의 조회 상한. 성공 이력이 없으면 비어 있음
    public Optional<LocalDateTime> findLastSucceededWindowTo() {
        Timestamp windowTo = jdbcTemplate.queryForObject("""
                SELECT max(window_to)
                  FROM seller_order_reconciliation_run
                 WHERE result = 'SUCCEEDED'
                """, Timestamp.class);
        return Optional.ofNullable(windowTo).map(Timestamp::toLocalDateTime);
    }

    // 미실행 알림의 기준 시각: 마지막 SUCCEEDED 실행이 끝난 시각, 성공 이력이 없으면 BASELINE(배포 시각).
    // 둘 다 없으면(운영자가 테이블을 비운 경우) 비어 있음
    public Optional<LocalDateTime> findLastSuccessOrBaselineAt() {
        Timestamp finishedAt = jdbcTemplate.queryForObject("""
                SELECT max(finished_at)
                  FROM seller_order_reconciliation_run
                 WHERE result IN ('SUCCEEDED', 'BASELINE')
                """, Timestamp.class);
        return Optional.ofNullable(finishedAt).map(Timestamp::toLocalDateTime);
    }
}
