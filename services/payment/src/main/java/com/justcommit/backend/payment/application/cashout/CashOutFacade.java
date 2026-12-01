package com.justcommit.backend.payment.application.cashout;

import com.justcommit.backend.common.exception.BusinessException;
import com.justcommit.backend.payment.client.member.MemberAccount;
import com.justcommit.backend.payment.client.member.MemberAccountClient;
import com.justcommit.backend.payment.domain.exception.PaymentErrorCode;
import com.justcommit.backend.payment.infrastructure.bank.BankTransferClient;
import com.justcommit.backend.payment.infrastructure.bank.BankTransferOutcome;
import com.justcommit.backend.payment.infrastructure.bank.BankTransferRequest;
import com.justcommit.backend.payment.infrastructure.metrics.CashOutMetrics;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.Optional;

// 인출 신청 흐름. 트랜잭션을 걸지 않는다: member 계좌 조회와 은행 지급은 DB 트랜잭션, 지갑 잠금 밖에서 한다
// 1. 같은 키 인출 건 확인 (잠금 없음) → 있으면 처음 결과, 금액이 다르면 409
// 2. member 계좌 조회 → 실패하면 지갑을 건드리지 않고 거절
// 3. Tx1: 지갑 잠금, 검증, 차감, 인출 건 PENDING(next_attempt_at = 지금 + 유예), CASH_OUT 원장
// 4. 은행 지급 한 번 (멱등 키 = 인출 건 ID) → 완료면 COMPLETED, 확정 실패면 FAILED + 잔액 복원,
//    확인 필요면 REVIEW_REQUIRED, 결과 불명과 은행 401이면 PENDING 유지 (유예가 지나면 CashOutRecoveryService가 조회해 확정)
@Slf4j
@Component
@RequiredArgsConstructor
public class CashOutFacade {

    static final int MAX_IDEMPOTENCY_KEY_LENGTH = 64;

    private final CashOutService cashOutService;
    private final MemberAccountClient memberAccountClient;
    private final BankTransferClient bankTransferClient;
    private final CashOutMetrics cashOutMetrics;

    public CashOutResult requestCashOut(Long memberId, String idempotencyKey, BigDecimal amount) {
        validateIdempotencyKey(idempotencyKey);
        CashOutService.requireValidAmount(amount);

        Optional<CashOutResult> existing = cashOutService.findExisting(memberId, idempotencyKey, amount);
        if (existing.isPresent()) {
            return existing.get();
        }

        MemberAccount account = memberAccountClient.getAccount(memberId);

        CashOutService.RequestOutcome outcome = cashOutService.request(memberId, idempotencyKey, amount, account);
        if (!outcome.created()) {
            return outcome.result();
        }

        Long cashOutId = outcome.result().cashOutId();
        transfer(cashOutId, account, amount);
        return cashOutService.getResult(cashOutId);
    }

    // 모든 반영은 PENDING일 때만이라, 유예가 지나 복구 스케줄러가 먼저 반영했으면 아무것도 바꾸지 않는다
    private void transfer(Long cashOutId, MemberAccount account, BigDecimal amount) {
        BankTransferOutcome outcome = bankTransferClient.transfer(new BankTransferRequest(
                String.valueOf(cashOutId), account.bankCode(), account.accountNo(), account.accountHolder(), amount));

        boolean applied = switch (outcome) {
            case BankTransferOutcome.Completed completed -> cashOutService.complete(cashOutId);
            case BankTransferOutcome.Failed failed -> {
                boolean failedNow = cashOutService.fail(cashOutId, failed.failureCode());
                if (failedNow) {
                    log.info("인출 확정 실패, 잔액 복원: cashOutId={}, failureCode={}", cashOutId, failed.failureCode());
                }
                yield failedNow;
            }
            case BankTransferOutcome.ReviewRequired review -> {
                boolean marked = cashOutService.markReviewRequired(cashOutId, review.reason());
                if (marked) {
                    log.error("인출 확인 필요(REVIEW_REQUIRED): cashOutId={}, 사유={}", cashOutId, review.reason());
                }
                yield marked;
            }
            case BankTransferOutcome.Unauthorized unauthorized -> {
                // 키 설정 문제: PENDING 유지, 키를 고치면 복구 스케줄러가 같은 키로 조회부터 이어 간다
                cashOutMetrics.bankUnauthorized();
                log.error("은행 인증 실패(401): BANK_API_KEY 설정 확인 필요. cashOutId={}, PENDING 유지", cashOutId);
                yield cashOutService.deferAfterAuthErrorOnRequest(cashOutId, unauthorized.reason());
            }
            case BankTransferOutcome.Unknown unknown -> {
                log.warn("인출 지급 결과 불명, PENDING 유지: cashOutId={}, 사유={}", cashOutId, unknown.reason());
                yield true;
            }
            case BankTransferOutcome.NotFound notFound -> true;
        };
        if (!applied) {
            log.info("인출 건이 PENDING이 아니어서 지급 결과를 반영하지 않음: cashOutId={}", cashOutId);
        }
    }

    private static void validateIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new BusinessException(PaymentErrorCode.INVALID_IDEMPOTENCY_KEY);
        }
    }
}
