package com.justcommit.backend.payment.application.recovery;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CashOutRecoveryPropertiesTest {

    private static final List<Duration> BACKOFF =
            List.of(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(15), Duration.ofMinutes(30));

    @Test
    @DisplayName("n번째 확보 뒤 간격은 n번째 값, 목록을 넘으면 마지막 값")
    void retryDelayAfter() {
        CashOutRecoveryProperties properties = properties(BACKOFF, 5);

        assertThat(properties.retryDelayAfter(1)).isEqualTo(Duration.ofMinutes(1));
        assertThat(properties.retryDelayAfter(2)).isEqualTo(Duration.ofMinutes(5));
        assertThat(properties.retryDelayAfter(3)).isEqualTo(Duration.ofMinutes(15));
        assertThat(properties.retryDelayAfter(4)).isEqualTo(Duration.ofMinutes(30));
        assertThat(properties.retryDelayAfter(9)).isEqualTo(Duration.ofMinutes(30));
    }

    @Test
    @DisplayName("간격이 max-attempts - 1개보다 적거나 0 이하면 시작하지 않는다")
    void rejectsInvalidDelays() {
        assertThatThrownBy(() -> properties(BACKOFF, 6)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> properties(List.of(Duration.ZERO), 2)).isInstanceOf(IllegalArgumentException.class);
    }

    private static CashOutRecoveryProperties properties(List<Duration> delays, int maxAttempts) {
        return new CashOutRecoveryProperties(Duration.ofMinutes(1), 100, Duration.ofSeconds(30), delays, maxAttempts,
                Duration.ofMinutes(5), Duration.ofMinutes(1));
    }
}
