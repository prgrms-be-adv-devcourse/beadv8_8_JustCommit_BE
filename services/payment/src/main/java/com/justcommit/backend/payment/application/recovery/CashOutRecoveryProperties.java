package com.justcommit.backend.payment.application.recovery;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;

// 결과 불명 인출(PENDING) 복구 설정. 값의 원본은 docs/reference/schedulers.md
@ConfigurationProperties("custom.payment.cash-out-recovery")
public record CashOutRecoveryProperties(
        // 스케줄러 실행 간격 (fixedDelay)
        @DefaultValue("1m") Duration interval,
        // 한 번 실행할 때 처리하는 최대 건수
        @DefaultValue("100") int batchSize,
        // 인출 건 생성 뒤 첫 확보까지. 신청 스레드가 은행 응답을 기다리는 동안(연결 3초 + 응답 5초) 집지 않게 충분히 길게
        @DefaultValue("30s") Duration firstDelay,
        // 결과 불명 뒤 다음 확보까지. n번째 확보 뒤에는 n번째 값
        @DefaultValue({"1m", "5m", "15m", "30m"}) List<Duration> retryDelays,
        // 확보 횟수가 이 값에 이르면 마지막 조회로 확정하지 못할 때 REVIEW_REQUIRED
        @DefaultValue("5") int maxAttempts,
        // 은행 401(API 키 설정 문제)일 때 다음 확보까지 (횟수에 넣지 않음)
        @DefaultValue("5m") Duration authErrorDelay,
        // 한 건을 확보한 뒤 다른 인스턴스가 다시 잡지 않게 next_attempt_at을 미루는 시간.
        // 한 건 처리의 최대 시간(조회 8초 + 재지급 8초 + DB 반영)보다 길게
        @DefaultValue("1m") Duration lease
) {

    public CashOutRecoveryProperties {
        if (batchSize < 1) {
            throw new IllegalArgumentException("cash-out-recovery.batch-size는 1 이상이어야 합니다.");
        }
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("cash-out-recovery.max-attempts는 1 이상이어야 합니다.");
        }
        // 마지막 확보는 REVIEW_REQUIRED라 그 전까지의 간격만 있으면 된다
        if (retryDelays.size() < maxAttempts - 1) {
            throw new IllegalArgumentException(
                    "cash-out-recovery.retry-delays는 max-attempts - 1개 이상이어야 합니다.");
        }
        retryDelays.forEach(delay -> requirePositive("retry-delays", delay));
        requirePositive("first-delay", firstDelay);
        requirePositive("auth-error-delay", authErrorDelay);
        requirePositive("lease", lease);
        retryDelays = List.copyOf(retryDelays);
    }

    // attempts번째 확보가 결과 불명으로 끝난 뒤의 다음 확보 간격
    public Duration retryDelayAfter(int attempts) {
        return retryDelays.get(Math.min(Math.max(attempts, 1), retryDelays.size()) - 1);
    }

    private static void requirePositive(String name, Duration value) {
        if (value.isNegative() || value.isZero()) {
            throw new IllegalArgumentException("cash-out-recovery." + name + "는 0보다 커야 합니다.");
        }
    }
}
