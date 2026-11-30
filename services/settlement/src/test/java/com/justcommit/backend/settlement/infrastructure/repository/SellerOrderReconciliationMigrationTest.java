package com.justcommit.backend.settlement.infrastructure.repository;

import com.justcommit.backend.common.testcontainers.SharedPostgres;
import com.justcommit.backend.settlement.application.sellerorderreconciliation.DetectedSellerOrderMismatch;
import com.justcommit.backend.settlement.domain.reconciliation.ReconciliationRunResult;
import com.justcommit.backend.settlement.domain.reconciliation.SellerOrderMismatchType;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

// V9 ~ V11 마이그레이션과 판매자 주문 대사 저장소 SQL을 빈 DB에 실제로 적용해 본다.
// 스프링 테스트들은 BeforeEach에서 실행 이력을 비우므로 기준 행(BASELINE)은 여기서 Flyway만으로 따로 본다
@Testcontainers(disabledWithoutDocker = true)
class SellerOrderReconciliationMigrationTest {

    @Test
    @DisplayName("V11은 배포 시각으로 BASELINE 행 1개를 넣고, 그 시각이 미실행 알림의 기준 시각이 된다")
    void insertsBaselineOnMigrate() {
        LocalDateTime before = LocalDateTime.now();
        JdbcTemplate jdbcTemplate = migratedDatabase();

        List<Map<String, Object>> rows = jdbcTemplate.queryForList("select * from seller_order_reconciliation_run");

        assertThat(rows).singleElement().satisfies(row -> {
            assertThat(row.get("result")).isEqualTo("BASELINE");
            assertThat(row.get("target_count")).isEqualTo(0);
            assertThat(row.get("mismatch_count")).isEqualTo(0);
            assertThat(row.get("failed_page_count")).isEqualTo(0);
            assertThat(row.get("window_from")).isNull();
            assertThat(row.get("window_to")).isNull();
        });
        LocalDateTime baselineAt = new SellerOrderReconciliationRunRepository(jdbcTemplate)
                .findLastSuccessOrBaselineAt().orElseThrow();
        assertThat(baselineAt).isCloseTo(before, within(1, ChronoUnit.MINUTES));
    }

    @Test
    @DisplayName("V9는 판매자 주문 종료 시각 칸(null 허용)과 null이 아닌 행만 거는 부분 인덱스를 만든다")
    void addsSellerOrderClosedAt() {
        JdbcTemplate jdbcTemplate = migratedDatabase();

        assertThat(jdbcTemplate.queryForObject("""
                select is_nullable from information_schema.columns
                 where table_name = 'settlement' and column_name = 'seller_order_closed_at'
                """, String.class)).isEqualTo("YES");
        assertThat(jdbcTemplate.queryForObject(
                "select indexdef from pg_indexes where indexname = 'idx_settlement_seller_order_closed_at'",
                String.class)).contains("WHERE (seller_order_closed_at IS NOT NULL)");
    }

    @Test
    @DisplayName("V10 불일치는 미해결 행에만 (seller_order_id, mismatch_type) 유니크, 해결하면 같은 불일치를 다시 기록한다")
    void unresolvedUniqueMismatch() {
        JdbcTemplate jdbcTemplate = migratedDatabase();
        SellerOrderReconciliationMismatchRepository repository =
                new SellerOrderReconciliationMismatchRepository(jdbcTemplate);
        DetectedSellerOrderMismatch mismatch = new DetectedSellerOrderMismatch(1L,
                SellerOrderMismatchType.MISSING_SETTLEMENT, "expected", "정산 없음");
        LocalDateTime now = LocalDateTime.now();

        assertThat(repository.insertIfAbsent(mismatch, now)).isTrue();
        assertThat(repository.insertIfAbsent(mismatch, now)).isFalse();
        jdbcTemplate.update("update seller_order_reconciliation_mismatch set resolved_at = now()");
        assertThat(repository.insertIfAbsent(mismatch, now)).isTrue();
        assertThat(repository.countUnresolved()).isEqualTo(1);
    }

    @Test
    @DisplayName("MISSING_SETTLEMENT는 그 판매자 주문의 정산이 있으면 넣지 않고, 없으면 넣는다 (같은 미해결 행이 있어도 넣지 않음)")
    void insertsMissingOnlyWithoutSettlement() {
        JdbcTemplate jdbcTemplate = migratedDatabase();
        SellerOrderReconciliationMismatchRepository repository =
                new SellerOrderReconciliationMismatchRepository(jdbcTemplate);
        LocalDateTime now = LocalDateTime.now();
        // 대사가 비교한 뒤 늦게 온 이벤트로 정산이 생긴 판매자 주문
        jdbcTemplate.update("""
                insert into settlement (seller_order_id, seller_id, sale_amount, fee, payout_amount, status,
                                        seller_burden_amount, next_attempt_at, created_at, updated_at)
                values (1, 7, 30000, 1500, 28500, 'PENDING', 0, ?, ?, ?)
                """, now, now, now);

        assertThat(repository.insertMissingIfNoSettlement(missing(1L), now)).isFalse();
        assertThat(repository.insertMissingIfNoSettlement(missing(2L), now)).isTrue();
        assertThat(repository.insertMissingIfNoSettlement(missing(2L), now)).isFalse();
        assertThat(jdbcTemplate.queryForList(
                "select seller_order_id from seller_order_reconciliation_mismatch", Long.class))
                .containsExactly(2L);
    }

    @Test
    @DisplayName("다음 회차의 조회 시작 후보는 마지막 SUCCEEDED 회차의 window_to (FAILED, BASELINE은 보지 않음)")
    void findsLastSucceededWindowTo() {
        JdbcTemplate jdbcTemplate = migratedDatabase();
        SellerOrderReconciliationRunRepository repository = new SellerOrderReconciliationRunRepository(jdbcTemplate);
        LocalDateTime base = LocalDateTime.of(2026, 11, 30, 9, 50);

        assertThat(repository.findLastSucceededWindowTo()).isEmpty();

        repository.insert(base, base, ReconciliationRunResult.SUCCEEDED, base.minusDays(2), base.minusMinutes(30),
                0, 0, 0);
        repository.insert(base.plusDays(1), base.plusDays(1), ReconciliationRunResult.FAILED, base.minusDays(1),
                base.plusDays(1).minusMinutes(30), 0, 0, 1);

        assertThat(repository.findLastSucceededWindowTo()).contains(base.minusMinutes(30));
    }

    private static DetectedSellerOrderMismatch missing(long sellerOrderId) {
        return new DetectedSellerOrderMismatch(sellerOrderId, SellerOrderMismatchType.MISSING_SETTLEMENT,
                "expected", "정산 없음");
    }

    private static JdbcTemplate migratedDatabase() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(SharedPostgres.createDatabase(),
                SharedPostgres.container().getUsername(), SharedPostgres.container().getPassword());
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
        return new JdbcTemplate(dataSource);
    }
}
