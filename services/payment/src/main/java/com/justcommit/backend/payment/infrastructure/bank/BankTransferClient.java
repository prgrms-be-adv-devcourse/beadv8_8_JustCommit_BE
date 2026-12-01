package com.justcommit.backend.payment.infrastructure.bank;

import java.math.BigDecimal;

// 인출 지급 은행. 트랜잭션 밖에서만 부른다. 멱등 키는 인출 건 ID
// 같은 멱등 키 + 같은 본문으로 다시 요청하면 은행은 두 번 보내지 않고 처음 결과를 돌려준다
public interface BankTransferClient {

    // 지급. NotFound는 돌려주지 않는다
    BankTransferOutcome transfer(BankTransferRequest request);

    // 지급 조회. amount는 지급 기록이 요청과 같은지 확인할 인출 금액
    BankTransferOutcome lookup(String idempotencyKey, BigDecimal amount);
}
