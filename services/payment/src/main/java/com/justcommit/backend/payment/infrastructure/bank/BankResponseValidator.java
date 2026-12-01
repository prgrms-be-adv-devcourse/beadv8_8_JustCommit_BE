package com.justcommit.backend.payment.infrastructure.bank;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

// 은행 지급 기록(data) 검증. POST 200, POST 422, GET 200이 모두 이 검증을 쓰고, 결과를 어떻게 반영할지는 호출하는 쪽이 정한다
// 순서: 필수값(transferId, idempotencyKey, status, amount) → 요청과 같은지(idempotencyKey, amount) → status, failureCode
final class BankResponseValidator {

    static final String COMPLETED = "COMPLETED";
    static final String FAILED = "FAILED";
    static final Set<String> KNOWN_FAILURE_CODES = Set.of("INVALID_ACCOUNT", "ACCOUNT_HOLDER_MISMATCH");

    private BankResponseValidator() {
    }

    static Verdict verify(BankApi.TransferData data, String expectedKey, long expectedAmount) {
        if (data == null) {
            return new Verdict.Incomplete("data 없음");
        }
        List<String> missing = new ArrayList<>();
        if (isBlank(data.transferId())) {
            missing.add("transferId");
        }
        if (isBlank(data.idempotencyKey())) {
            missing.add("idempotencyKey");
        }
        if (isBlank(data.status())) {
            missing.add("status");
        }
        if (data.amount() == null) {
            missing.add("amount");
        }
        if (!missing.isEmpty()) {
            return new Verdict.Incomplete("필수값 누락 " + String.join(", ", missing));
        }

        if (!expectedKey.equals(data.idempotencyKey())) {
            return new Verdict.Mismatch("idempotencyKey 불일치");
        }
        if (data.amount() != expectedAmount) {
            return new Verdict.Mismatch("amount 불일치");
        }

        return switch (data.status()) {
            case COMPLETED -> new Verdict.Completed(data.transferId());
            // Set.of는 null을 넣어 contains하면 예외라 먼저 확인한다
            case FAILED -> data.failureCode() != null && KNOWN_FAILURE_CODES.contains(data.failureCode())
                    ? new Verdict.Failed(data.transferId(), data.failureCode())
                    : new Verdict.Incomplete(data.failureCode() == null ? "failureCode 누락" : "알 수 없는 failureCode");
            default -> new Verdict.Incomplete("알 수 없는 status");
        };
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    sealed interface Verdict {

        record Completed(String transferId) implements Verdict {
        }

        record Failed(String transferId, String failureCode) implements Verdict {
        }

        // 필수값 누락, 알 수 없는 status, failureCode
        record Incomplete(String reason) implements Verdict {
        }

        // 요청과 다른 지급 기록 (idempotencyKey, amount)
        record Mismatch(String reason) implements Verdict {
        }
    }
}
