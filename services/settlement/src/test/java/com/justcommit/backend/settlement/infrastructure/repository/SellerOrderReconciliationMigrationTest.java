package com.justcommit.backend.settlement.infrastructure.repository;

import com.justcommit.backend.common.testcontainers.SharedPostgres;
import com.justcommit.backend.settlement.application.sellerorderreconciliation.DetectedSellerOrderMismatch;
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

// V9 ~ V11 마이그레이션을 빈 DB에 실제로 적용해 본다. 스프링 테스트들은 BeforeEach에서 실행 이력을 비우므로
// 기준 행(BASELINE)은 여기서 Flyway만으로 따로 본다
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

    private static JdbcTemplate migratedDatabase() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(SharedPostgres.createDatabase(),
                SharedPostgres.container().getUsername(), SharedPostgres.container().getPassword());
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
        return new JdbcTemplate(dataSource);
    }
}
