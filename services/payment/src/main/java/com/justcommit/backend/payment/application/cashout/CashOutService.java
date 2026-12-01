package com.justcommit.backend.payment.application.cashout;

import com.justcommit.backend.common.exception.BusinessException;
import com.justcommit.backend.payment.application.MemberWalletDepositor;
import com.justcommit.backend.payment.application.recovery.CashOutRecoveryProperties;
import com.justcommit.backend.payment.client.member.MemberAccount;
import com.justcommit.backend.payment.domain.CashOut;
import com.justcommit.backend.payment.domain.CashOutStatus;
import com.justcommit.backend.payment.domain.RefType;
import com.justcommit.backend.payment.domain.Wallet;
import com.justcommit.backend.payment.domain.WalletTransaction;
import com.justcommit.backend.payment.domain.exception.PaymentErrorCode;
import com.justcommit.backend.payment.infrastructure.crypto.AccountNoCipher;
import com.justcommit.backend.payment.infrastructure.repository.CashOutRecoveryTarget;
import com.justcommit.backend.payment.infrastructure.repository.CashOutRepository;
import com.justcommit.backend.payment.infrastructure.repository.WalletRepository;
import com.justcommit.backend.payment.infrastructure.repository.WalletTransactionRepository;
import com.justcommit.backend.payment.presentation.dto.CashOutHistoryResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

// 인출의 DB 작업. 트랜잭션은 메서드 하나씩이고, member, 은행 호출은 CashOutFacade, CashOutRecoveryService가 트랜잭션 밖에서 한다
// 잠금 순서: 회원 지갑 → 인출 건 → (미수금이 있을 때만) REVENUE. 지갑을 잠그지 않는 반영은 인출 건 행만 바꾼다
@Service
@RequiredArgsConstructor
public class CashOutService {

    private final WalletRepository walletRepository;
    private final WalletTransactionRepository walletTransactionRepository;
    private final CashOutRepository cashOutRepository;
    private final AccountNoCipher accountNoCipher;
    private final MemberWalletDepositor memberWalletDepositor;
    private final CashOutRecoveryProperties recoveryProperties;
    private final Clock clock;

    static final int MAX_LAST_ERROR_LENGTH = 255;

    // 잠금 없이 같은 키 인출 건을 찾는다. 금액이 다르면 409
    @Transactional(readOnly = true)
    public Optional<CashOutResult> findExisting(Long memberId, String idempotencyKey, BigDecimal amount) {
        return walletRepository.findByMemberId(memberId)
                .flatMap(wallet -> cashOutRepository.findByWalletIdAndIdempotencyKey(wallet.getId(), idempotencyKey))
                .map(cashOut -> toExistingResult(cashOut, amount));
    }

    // Tx1: 회원 지갑을 잠그고 검증 → 차감 → 인출 건 PENDING → CASH_OUT 원장. 회원 지갑 하나만 잠근다
    // 같은 키 인출 건이 이미 있으면(동시 요청) 아무것도 바꾸지 않고 처음 결과를 돌려준다 (created = false)
    @Transactional
    public RequestOutcome request(Long memberId, String idempotencyKey, BigDecimal amount, MemberAccount account) {
        requireValidAmount(amount);

        // 지갑이 없으면 잔액 0으로 보고 한도 초과 (지갑을 만들지 않음)
        Wallet wallet = walletRepository.findByMemberIdForUpdate(memberId)
                .orElseThrow(() -> new BusinessException(PaymentErrorCode.CASH_OUT_LIMIT_EXCEEDED));

        Optional<CashOut> existing = cashOutRepository.findByWalletIdAndIdempotencyKey(wallet.getId(), idempotencyKey);
        if (existing.isPresent()) {
            return new RequestOutcome(toExistingResult(existing.get(), amount), false);
        }

        if (wallet.getReceivable().signum() > 0) {
            throw new BusinessException(PaymentErrorCode.RECEIVABLE_REMAINING);
        }
        if (!wallet.hasEnoughBalance(amount)) {
            throw new BusinessException(PaymentErrorCode.CASH_OUT_LIMIT_EXCEEDED);
        }

        LocalDateTime now = now();
        wallet.debit(amount);
        CashOut cashOut = cashOutRepository.saveAndFlush(CashOut.pending(
                wallet.getId(), amount, idempotencyKey, account.bankCode(),
                accountNoCipher.encrypt(account.accountNo()), account.accountLast4(), account.accountHolder(), now,
                now.plus(recoveryProperties.firstDelay())));
        walletTransactionRepository.save(WalletTransaction.cashOut(wallet, cashOut.getId(), amount, now));

        return new RequestOutcome(new CashOutResult(cashOut.getId(), amount, cashOut.getStatus(),
                cashOut.getAccountLast4(), wallet.getBalance()), true);
    }

    // 지급 완료 반영: PENDING일 때만 COMPLETED. 지갑은 잠그지 않는다
    @Transactional
    public boolean complete(Long cashOutId) {
        return cashOutRepository.markCompleted(cashOutId, now()) == 1;
    }

    // 확정 실패 반영: 회원 지갑 잠금 → PENDING일 때만 FAILED → 잔액 복원(CASH_OUT_RESTORE, 미수금이 있으면 먼저 차감).
    // 신청 스레드와 복구 스케줄러가 함께 불러도 지갑 잠금 뒤 조건부 update가 1건인 쪽만 복원한다
    @Transactional
    public boolean fail(Long cashOutId, String failureCode) {
        CashOut cashOut = cashOutRepository.findById(cashOutId)
                .orElseThrow(() -> new IllegalStateException("인출 건이 없습니다: " + cashOutId));
        if (cashOut.getStatus() != CashOutStatus.PENDING) {
            return false;
        }
        Wallet wallet = walletRepository.findByIdForUpdate(cashOut.getWalletId())
                .orElseThrow(() -> new BusinessException(PaymentErrorCode.WALLET_NOT_FOUND));

        LocalDateTime now = now();
        if (cashOutRepository.markFailed(cashOutId, failureCode, now) == 0) {
            return false;
        }
        BigDecimal amount = cashOut.getAmount();
        memberWalletDepositor.deposit(wallet, amount,
                lockedWallet -> WalletTransaction.cashOutRestore(lockedWallet, cashOutId, amount, now));
        return true;
    }

    // 신청 직후 은행 응답이 확인 필요: PENDING일 때만 REVIEW_REQUIRED. 잔액은 복원하지 않는다
    @Transactional
    public boolean markReviewRequired(Long cashOutId, String reason) {
        return cashOutRepository.markReviewRequired(cashOutId, truncate(reason), now()) == 1;
    }

    // ===== 결과 불명 복구 스케줄러 =====

    // 다음 확보 시각이 지난 PENDING 한 건을 SKIP LOCKED로 잡고 횟수 +1, 임대(next_attempt_at = 지금 + lease)를 건 뒤 커밋한다.
    // 은행 조회는 이 트랜잭션 밖에서 한다. 처리 중 인스턴스가 죽어도 임대가 끝나면 다시 대상이 된다
    @Transactional
    public Optional<CashOutRecoveryTarget> claimNextRecoveryTarget() {
        LocalDateTime now = now();
        LocalDateTime leasedUntil = now.plus(recoveryProperties.lease());
        return cashOutRepository.lockNextRecoveryTarget(now)
                .flatMap(id -> {
                    cashOutRepository.leaseRecovery(id, leasedUntil, now);
                    return cashOutRepository.findRecoveryTarget(id);
                });
    }

    // 재지급 직전 처리권 확인: 임대가 아직 남았고, 그사이 다른 인스턴스가 다시 잡거나 다른 경로가 확정하지 않았는지
    @Transactional(readOnly = true)
    public boolean holdsLease(CashOutRecoveryTarget target) {
        return now().isBefore(target.leasedUntil())
                && cashOutRepository.holdsLease(target.id(), target.attemptCount(), target.leasedUntil());
    }

    // 결과 불명 보류: 처리권이 있을 때만 다음 확보 시각을 백오프(retry-delays)만큼 미룬다. 횟수는 확보 때 올린 값 그대로
    @Transactional
    public boolean deferRecovery(CashOutRecoveryTarget target, String reason) {
        LocalDateTime now = now();
        return cashOutRepository.deferRecovery(target.id(), target.attemptCount(), target.leasedUntil(),
                target.attemptCount(), now.plus(recoveryProperties.retryDelayAfter(target.attemptCount())),
                truncate(reason), now) == 1;
    }

    // 은행 401 보류: 처리권이 있을 때만. 키 설정 문제라 확보 때 올린 횟수를 되돌리고 auth-error-delay 뒤로 미룬다
    @Transactional
    public boolean deferAfterAuthError(CashOutRecoveryTarget target, String reason) {
        LocalDateTime now = now();
        return cashOutRepository.deferRecovery(target.id(), target.attemptCount(), target.leasedUntil(),
                target.attemptCount() - 1, now.plus(recoveryProperties.authErrorDelay()), truncate(reason), now) == 1;
    }

    // 신청 직후 지급이 은행 401: PENDING 유지, 사유를 남기고 auth-error-delay 뒤에 복구 스케줄러가 조회하게 한다
    @Transactional
    public boolean deferAfterAuthErrorOnRequest(Long cashOutId, String reason) {
        LocalDateTime now = now();
        return cashOutRepository.deferAfterAuthErrorOnRequest(cashOutId,
                now.plus(recoveryProperties.authErrorDelay()), truncate(reason), now) == 1;
    }

    // 복구 스케줄러의 REVIEW_REQUIRED: 처리권이 있을 때만. 잔액은 복원하지 않는다
    @Transactional
    public boolean markReviewRequired(CashOutRecoveryTarget target, String reason) {
        return cashOutRepository.markReviewRequiredByRecovery(target.id(), target.attemptCount(),
                target.leasedUntil(), truncate(reason), now()) == 1;
    }

    @Transactional(readOnly = true)
    public CashOutResult getResult(Long cashOutId) {
        CashOut cashOut = cashOutRepository.findById(cashOutId)
                .orElseThrow(() -> new IllegalStateException("인출 건이 없습니다: " + cashOutId));
        return toResult(cashOut);
    }

    // 인출 내역: 지갑이 없으면 빈 목록 (지갑을 만들지 않음)
    @Transactional(readOnly = true)
    public Page<CashOutHistoryResponse> getCashOuts(Long memberId, Pageable pageable) {
        return walletRepository.findByMemberId(memberId)
                .map(wallet -> cashOutRepository.findByWalletId(wallet.getId(), pageable)
                        .map(CashOutHistoryResponse::from))
                .orElseGet(() -> Page.empty(pageable));
    }

    private CashOutResult toExistingResult(CashOut cashOut, BigDecimal requestedAmount) {
        if (!cashOut.isSameRequest(requestedAmount)) {
            throw new BusinessException(PaymentErrorCode.IDEMPOTENCY_KEY_CONFLICT);
        }
        return toResult(cashOut);
    }

    private CashOutResult toResult(CashOut cashOut) {
        BigDecimal balanceAfter = walletTransactionRepository
                .findByWallet_IdAndRefTypeAndRefId(cashOut.getWalletId(), RefType.CASH_OUT, cashOut.getId())
                .map(WalletTransaction::getBalanceAfter)
                .orElseThrow(() -> new IllegalStateException("인출 원장 행이 없습니다: " + cashOut.getId()));
        return new CashOutResult(cashOut.getId(), cashOut.getAmount(), cashOut.getStatus(),
                cashOut.getAccountLast4(), balanceAfter);
    }

    // DB 칸(timestamp(6))과 같은 정밀도로 맞춰 임대 값 비교가 어긋나지 않게
    private LocalDateTime now() {
        return LocalDateTime.now(clock).truncatedTo(ChronoUnit.MICROS);
    }

    private static String truncate(String reason) {
        return reason.length() <= MAX_LAST_ERROR_LENGTH ? reason : reason.substring(0, MAX_LAST_ERROR_LENGTH);
    }

    // 0보다 큰 원 단위 금액만 (소수 금액은 numeric(19, 0) 칸에서 반올림되므로 거절)
    static void requireValidAmount(BigDecimal amount) {
        if (amount == null || amount.signum() <= 0 || amount.stripTrailingZeros().scale() > 0) {
            throw new BusinessException(PaymentErrorCode.INVALID_AMOUNT);
        }
    }

    // created: 이번 요청이 차감하고 인출 건을 만들었는지 (false면 같은 키의 기존 결과)
    public record RequestOutcome(CashOutResult result, boolean created) {
    }
}
