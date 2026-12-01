package com.justcommit.backend.payment.infrastructure.bank;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

// 기본 은행 (custom.bank.mode=fake). 메모리에 키별 결과를 기록하고, 같은 멱등 키면 처음 결과를 돌려준다
// 모의 은행 서버의 끝자리 규칙 중 확정 실패만 흉내 낸다: 계좌번호 끝 0000 → INVALID_ACCOUNT, 8888 → ACCOUNT_HOLDER_MISMATCH.
// 나머지는 지급 완료. 같은 키에 다른 금액이면 409처럼 ReviewRequired
// 앱을 다시 시작하면 기록이 사라진다. 모의 은행 서버로 보내려면 custom.bank.mode=http (BankClientConfig)
@Component
@ConditionalOnProperty(prefix = "custom.bank", name = "mode", havingValue = "fake", matchIfMissing = true)
public class FakeBankTransferClient implements BankTransferClient {

    private final Map<String, Recorded> records = new ConcurrentHashMap<>();

    @Override
    public BankTransferOutcome transfer(BankTransferRequest request) {
        Recorded recorded = records.computeIfAbsent(request.idempotencyKey(),
                key -> new Recorded(request.amount(), decide(request.accountNo())));
        if (recorded.amount().compareTo(request.amount()) != 0) {
            return new BankTransferOutcome.ReviewRequired("POST 409 IDEMPOTENCY_KEY_REUSED");
        }
        return recorded.outcome();
    }

    @Override
    public BankTransferOutcome lookup(String idempotencyKey, BigDecimal amount) {
        Recorded recorded = records.get(idempotencyKey);
        if (recorded == null) {
            return new BankTransferOutcome.NotFound();
        }
        if (recorded.amount().compareTo(amount) != 0) {
            return new BankTransferOutcome.ReviewRequired("GET 200 amount 불일치");
        }
        return recorded.outcome();
    }

    private static BankTransferOutcome decide(String accountNo) {
        String transferId = "FAKE-" + UUID.randomUUID();
        if (accountNo.endsWith("0000")) {
            return new BankTransferOutcome.Failed(transferId, "INVALID_ACCOUNT");
        }
        if (accountNo.endsWith("8888")) {
            return new BankTransferOutcome.Failed(transferId, "ACCOUNT_HOLDER_MISMATCH");
        }
        return new BankTransferOutcome.Completed(transferId);
    }

    private record Recorded(BigDecimal amount, BankTransferOutcome outcome) {
    }
}
