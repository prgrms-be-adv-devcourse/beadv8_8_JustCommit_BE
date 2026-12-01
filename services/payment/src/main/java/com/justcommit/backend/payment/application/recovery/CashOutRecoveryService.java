package com.justcommit.backend.payment.application.recovery;

import com.justcommit.backend.payment.application.cashout.CashOutService;
import com.justcommit.backend.payment.infrastructure.bank.BankTransferClient;
import com.justcommit.backend.payment.infrastructure.bank.BankTransferOutcome;
import com.justcommit.backend.payment.infrastructure.bank.BankTransferRequest;
import com.justcommit.backend.payment.infrastructure.crypto.AccountNoCipher;
import com.justcommit.backend.payment.infrastructure.metrics.CashOutMetrics;
import com.justcommit.backend.payment.infrastructure.repository.CashOutRecoveryTarget;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Optional;

// 결과 불명 인출 복구: 다음 확보 시각이 지난 PENDING 인출을 한 건씩 확보(SKIP LOCKED + 횟수 +1 + 임대) → 은행 조회(트랜잭션 밖) → 반영
//
// - 조회 200 COMPLETED → COMPLETED, 200 FAILED → FAILED + 잔액 복원, 그 밖의 200 → REVIEW_REQUIRED
// - 조회 404 → 같은 키(인출 건 ID)와 신청 시점 스냅샷으로 재지급, 결과는 지급 응답대로 반영. 재지급 직전에 처리권을 다시 확인한다
// - 조회 5xx, 타임아웃 등 → 다음 확보로 미룸 (retry-delays 백오프)
// - 401 → PENDING 유지, 확보 횟수에 넣지 않고 auth-error-delay 뒤 다시. 키를 고치면 다음 확보에서 조회부터 이어 간다
// - 확보 횟수가 max-attempts에 이르면 마지막 조회로 COMPLETED, FAILED만 확정하고,
//   404여도 재지급하지 않고 결과 불명과 함께 REVIEW_REQUIRED (401은 이 확보를 세지 않으므로 다음에 다시 마지막 조회)
// - COMPLETED, FAILED는 은행 확정 결과라 누가 반영해도 같으므로 PENDING만 확인한다 (신청 스레드와 같은 메서드).
//   보류와 REVIEW_REQUIRED는 확보할 때의 횟수와 임대 값까지 확인해 이전 작업자의 늦은 반영을 막는다
@Slf4j
@Service
@RequiredArgsConstructor
public class CashOutRecoveryService {

    private final CashOutService cashOutService;
    private final BankTransferClient bankTransferClient;
    private final AccountNoCipher accountNoCipher;
    private final CashOutMetrics cashOutMetrics;
    private final CashOutRecoveryProperties properties;

    // @return 이번 실행에 확보해 처리한 건수
    public int recoverDue() {
        int processed = 0;
        try {
            while (processed < properties.batchSize()) {
                Optional<CashOutRecoveryTarget> claimed = cashOutService.claimNextRecoveryTarget();
                if (claimed.isEmpty()) {
                    break;
                }
                CashOutRecoveryTarget target = claimed.get();
                processed++;
                try {
                    recover(target);
                } catch (RuntimeException e) {
                    // 한 건 실패가 배치를 멈추지 않게. 임대가 끝나면(next_attempt_at = leasedUntil) 다시 잡힌다
                    log.error("인출 복구 처리 실패: cashOutId={}, cause={}", target.id(), e.getClass().getSimpleName());
                }
            }
        } finally {
            cashOutMetrics.refresh();
        }
        return processed;
    }

    private void recover(CashOutRecoveryTarget target) {
        boolean lastAttempt = reachedLimit(target);
        BankTransferOutcome outcome = bankTransferClient.lookup(target.bankIdempotencyKey(), target.amount());

        switch (outcome) {
            case BankTransferOutcome.Completed completed -> complete(target);
            case BankTransferOutcome.Failed failed -> fail(target, failed.failureCode());
            case BankTransferOutcome.ReviewRequired review -> reviewRequired(target, review.reason());
            case BankTransferOutcome.Unauthorized unauthorized -> authError(target, unauthorized.reason());
            case BankTransferOutcome.NotFound notFound -> {
                if (lastAttempt) {
                    reviewRequired(target, limitReason(target, "GET 404 TRANSFER_NOT_FOUND"));
                } else {
                    retransfer(target);
                }
            }
            case BankTransferOutcome.Unknown unknown -> {
                if (lastAttempt) {
                    reviewRequired(target, limitReason(target, unknown.reason()));
                } else {
                    defer(target, unknown.reason());
                }
            }
        }
    }

    // 조회 404: 같은 키와 신청 시점 스냅샷으로 다시 보낸다. 은행은 같은 키 + 같은 본문이면 기록을 하나만 남긴다
    private void retransfer(CashOutRecoveryTarget target) {
        if (!cashOutService.holdsLease(target)) {
            log.info("처리권이 없어 재지급하지 않음: cashOutId={}", target.id());
            return;
        }
        BankTransferOutcome outcome = bankTransferClient.transfer(new BankTransferRequest(
                target.bankIdempotencyKey(), target.bankCode(), accountNoCipher.decrypt(target.accountNoEnc()),
                target.accountHolder(), target.amount()));

        switch (outcome) {
            case BankTransferOutcome.Completed completed -> complete(target);
            case BankTransferOutcome.Failed failed -> fail(target, failed.failureCode());
            case BankTransferOutcome.ReviewRequired review -> reviewRequired(target, review.reason());
            case BankTransferOutcome.Unauthorized unauthorized -> authError(target, unauthorized.reason());
            case BankTransferOutcome.Unknown unknown -> defer(target, unknown.reason());
            case BankTransferOutcome.NotFound notFound -> defer(target, "POST 결과 없음");
        }
    }

    private boolean reachedLimit(CashOutRecoveryTarget target) {
        return target.attemptCount() >= properties.maxAttempts();
    }

    private static String limitReason(CashOutRecoveryTarget target, String reason) {
        return reason + ", 자동 복구 한도 도달(확보 " + target.attemptCount() + "회)";
    }

    private void complete(CashOutRecoveryTarget target) {
        if (cashOutService.complete(target.id())) {
            log.info("결과 불명 인출 완료 반영: cashOutId={}", target.id());
        } else {
            logChangedElsewhere(target);
        }
    }

    private void fail(CashOutRecoveryTarget target, String failureCode) {
        if (cashOutService.fail(target.id(), failureCode)) {
            log.info("결과 불명 인출 확정 실패, 잔액 복원: cashOutId={}, failureCode={}", target.id(), failureCode);
        } else {
            logChangedElsewhere(target);
        }
    }

    private void defer(CashOutRecoveryTarget target, String reason) {
        if (!cashOutService.deferRecovery(target, reason)) {
            logChangedElsewhere(target);
        }
    }

    // 은행 401: 키 설정 문제라 이 인출 건 탓이 아니다. 지표와 ERROR 로그로 알리고 횟수를 세지 않고 미룬다
    private void authError(CashOutRecoveryTarget target, String reason) {
        cashOutMetrics.bankUnauthorized();
        if (!cashOutService.deferAfterAuthError(target, reason)) {
            logChangedElsewhere(target);
            return;
        }
        log.error("은행 인증 실패(401): BANK_API_KEY 설정 확인 필요. cashOutId={}, 사유={}, {} 뒤 다시 조회",
                target.id(), reason, properties.authErrorDelay());
    }

    private void reviewRequired(CashOutRecoveryTarget target, String reason) {
        if (!cashOutService.markReviewRequired(target, reason)) {
            logChangedElsewhere(target);
            return;
        }
        log.error("인출 확인 필요(REVIEW_REQUIRED): cashOutId={}, 사유={}", target.id(), reason);
    }

    private void logChangedElsewhere(CashOutRecoveryTarget target) {
        log.info("다른 경로가 먼저 처리했거나 처리권이 없어 건너뜀: cashOutId={}", target.id());
    }
}
