package com.justcommit.backend.payment.infrastructure.bank;

import com.justcommit.backend.payment.infrastructure.bank.BankResponseValidator.Verdict;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

// 지급 기록 검증 순서: 필수값 → 요청과 같은지 → status, failureCode
class BankResponseValidatorTest {

    @Test
    @DisplayName("COMPLETED와 알려진 failureCode의 FAILED만 확정으로 본다")
    void definiteResults() {
        assertThat(verify(new BankApi.TransferData("tr-1", "15", "COMPLETED", null, 35000L)))
                .isEqualTo(new Verdict.Completed("tr-1"));
        assertThat(verify(new BankApi.TransferData("tr-1", "15", "FAILED", "INVALID_ACCOUNT", 35000L)))
                .isEqualTo(new Verdict.Failed("tr-1", "INVALID_ACCOUNT"));
    }

    @Test
    @DisplayName("필수값이 빠지면 불일치보다 먼저 누락으로 본다")
    void missingBeforeMismatch() {
        assertThat(verify(new BankApi.TransferData("tr-1", "16", "COMPLETED", null, null)))
                .isEqualTo(new Verdict.Incomplete("필수값 누락 amount"));
        assertThat(verify(null)).isInstanceOf(Verdict.Incomplete.class);
        assertThat(verify(new BankApi.TransferData(" ", "15", "COMPLETED", null, 35000L)))
                .isEqualTo(new Verdict.Incomplete("필수값 누락 transferId"));
    }

    @Test
    @DisplayName("idempotencyKey, amount가 요청과 다르면 status와 관계없이 불일치")
    void mismatch() {
        assertThat(verify(new BankApi.TransferData("tr-1", "16", "FAILED", "ACCOUNT_FROZEN", 35000L)))
                .isEqualTo(new Verdict.Mismatch("idempotencyKey 불일치"));
        assertThat(verify(new BankApi.TransferData("tr-1", "15", "COMPLETED", null, 35001L)))
                .isEqualTo(new Verdict.Mismatch("amount 불일치"));
    }

    @Test
    @DisplayName("failureCode가 없거나 모르는 값, 모르는 status는 누락으로 본다")
    void unknownCodes() {
        assertThat(verify(new BankApi.TransferData("tr-1", "15", "FAILED", null, 35000L)))
                .isEqualTo(new Verdict.Incomplete("failureCode 누락"));
        assertThat(verify(new BankApi.TransferData("tr-1", "15", "FAILED", "ACCOUNT_FROZEN", 35000L)))
                .isEqualTo(new Verdict.Incomplete("알 수 없는 failureCode"));
        assertThat(verify(new BankApi.TransferData("tr-1", "15", "PROCESSING", null, 35000L)))
                .isEqualTo(new Verdict.Incomplete("알 수 없는 status"));
    }

    private static Verdict verify(BankApi.TransferData data) {
        return BankResponseValidator.verify(data, "15", 35000L);
    }
}
