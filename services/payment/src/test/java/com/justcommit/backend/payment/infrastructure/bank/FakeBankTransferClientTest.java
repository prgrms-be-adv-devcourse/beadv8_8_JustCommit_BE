package com.justcommit.backend.payment.infrastructure.bank;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

class FakeBankTransferClientTest {

    private final FakeBankTransferClient client = new FakeBankTransferClient();

    @Test
    @DisplayName("같은 키는 처음 결과를 돌려주고, 조회도 같은 결과. 기록이 없으면 NotFound")
    void recordsByKey() {
        BankTransferOutcome first = client.transfer(request("1", "11122233334444", "3000"));

        assertThat(first).isInstanceOf(BankTransferOutcome.Completed.class);
        assertThat(client.transfer(request("1", "11122233334444", "3000"))).isEqualTo(first);
        assertThat(client.lookup("1", new BigDecimal("3000"))).isEqualTo(first);
        assertThat(client.lookup("2", new BigDecimal("3000"))).isInstanceOf(BankTransferOutcome.NotFound.class);
    }

    @Test
    @DisplayName("계좌번호 끝 0000, 8888은 확정 실패")
    void definiteFailures() {
        assertThat(client.transfer(request("1", "11122233330000", "3000")))
                .isInstanceOfSatisfying(BankTransferOutcome.Failed.class,
                        failed -> assertThat(failed.failureCode()).isEqualTo("INVALID_ACCOUNT"));
        assertThat(client.transfer(request("2", "11122233338888", "3000")))
                .isInstanceOfSatisfying(BankTransferOutcome.Failed.class,
                        failed -> assertThat(failed.failureCode()).isEqualTo("ACCOUNT_HOLDER_MISMATCH"));
    }

    @Test
    @DisplayName("같은 키에 다른 금액이면 ReviewRequired")
    void sameKeyDifferentAmount() {
        client.transfer(request("1", "11122233334444", "3000"));

        assertThat(client.transfer(request("1", "11122233334444", "4000")))
                .isInstanceOf(BankTransferOutcome.ReviewRequired.class);
        assertThat(client.lookup("1", new BigDecimal("4000")))
                .isInstanceOf(BankTransferOutcome.ReviewRequired.class);
    }

    private static BankTransferRequest request(String key, String accountNo, String amount) {
        return new BankTransferRequest(key, "004", accountNo, "홍길동", new BigDecimal(amount));
    }
}
