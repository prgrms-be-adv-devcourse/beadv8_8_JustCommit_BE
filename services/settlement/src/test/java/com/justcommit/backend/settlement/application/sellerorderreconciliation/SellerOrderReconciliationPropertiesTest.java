package com.justcommit.backend.settlement.application.sellerorderreconciliation;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SellerOrderReconciliationPropertiesTest {

    private static SellerOrderReconciliationProperties of(Duration lookback, Duration grace, int pageSize) {
        return new SellerOrderReconciliationProperties(true, "0 50 9 * * *", lookback, grace, pageSize);
    }

    @Test
    @DisplayName("설정이 없으면 09:50 실행, 최근 2일, 유예 30분, 페이지 100개")
    void bindsDefaults() {
        SellerOrderReconciliationProperties properties = new Binder(new MapConfigurationPropertySource(Map.of()))
                .bindOrCreate("custom.settlement.seller-order-reconciliation",
                        SellerOrderReconciliationProperties.class);

        assertThat(properties.enabled()).isTrue();
        assertThat(properties.cron()).isEqualTo("0 50 9 * * *");
        assertThat(properties.lookback()).isEqualTo(Duration.ofDays(2));
        assertThat(properties.grace()).isEqualTo(Duration.ofMinutes(30));
        assertThat(properties.pageSize()).isEqualTo(100);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 101})
    @DisplayName("페이지 크기는 1~100 (market API 상한)")
    void rejectsPageSizeOutOfRange(int pageSize) {
        assertThatThrownBy(() -> of(Duration.ofDays(2), Duration.ofMinutes(30), pageSize))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("조회 범위와 유예 시간은 0보다 커야 한다")
    void rejectsNonPositiveDurations() {
        assertThatThrownBy(() -> of(Duration.ZERO, Duration.ofMinutes(30), 100))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> of(Duration.ofDays(2), Duration.ZERO, 100))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("유예 시간이 조회 범위보다 길거나 같으면 기간이 비어 거절한다")
    void rejectsGraceNotShorterThanLookback() {
        assertThatThrownBy(() -> of(Duration.ofHours(1), Duration.ofHours(1), 100))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
