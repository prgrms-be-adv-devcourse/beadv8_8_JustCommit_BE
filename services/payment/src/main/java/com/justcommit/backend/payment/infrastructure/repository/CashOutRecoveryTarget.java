package com.justcommit.backend.payment.infrastructure.repository;

import java.math.BigDecimal;
import java.time.LocalDateTime;

// 복구 스케줄러가 확보한 인출 한 건 (엔티티를 불러오지 않음). 재지급은 이 신청 시점 스냅샷으로 보낸다
// attemptCount: 이번 확보까지 센 횟수, leasedUntil: 확보할 때 건 임대 값(next_attempt_at). 반영할 때 둘 다 그대로일 때만 바꾼다
// accountNoEnc는 암호문이다. 재지급 직전에만 복호화하고 toString에 넣지 않는다
public record CashOutRecoveryTarget(
        Long id,
        BigDecimal amount,
        String bankCode,
        String accountNoEnc,
        String accountHolder,
        LocalDateTime requestedAt,
        int attemptCount,
        LocalDateTime leasedUntil
) {

    // 은행 멱등 키 = 인출 건 ID (회원이 보낸 Idempotency-Key가 아님)
    public String bankIdempotencyKey() {
        return String.valueOf(id);
    }

    @Override
    public String toString() {
        return "CashOutRecoveryTarget[id=" + id + ", amount=" + amount + ", bankCode=" + bankCode
                + ", requestedAt=" + requestedAt + ", attemptCount=" + attemptCount
                + ", leasedUntil=" + leasedUntil + "]";
    }
}
