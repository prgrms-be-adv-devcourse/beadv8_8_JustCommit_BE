package com.justcommit.backend.payment.infrastructure.bank;

import com.justcommit.backend.payment.infrastructure.bank.BankResponseValidator.Verdict;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.math.BigDecimal;
import java.util.Set;

// 모의 은행 서버로 지급, 조회한다 (custom.bank.mode=http, 빈 등록은 BankClientConfig)
//
// 지급(POST)
// - 200 + 검증 통과(COMPLETED) → Completed
// - 422 + 검증 통과(FAILED, 알려진 failureCode) → Failed
// - 200, 422인데 필수값 누락, 알 수 없는 status, failureCode → Unknown
// - 200, 422인데 idempotencyKey, amount 불일치 → ReviewRequired
// - 400 INVALID_IDEMPOTENCY_KEY, BAD_REQUEST_DATA, 409 IDEMPOTENCY_KEY_REUSED → ReviewRequired
// - 401 UNAUTHORIZED → Unauthorized
// - 500, 503, 타임아웃, 연결 실패, 그 밖의 모든 응답 → Unknown
//
// 지급 조회(GET)
// - 200 + 검증 통과 → Completed 또는 Failed
// - 200인데 누락, 불일치, 알 수 없는 status, failureCode → ReviewRequired
// - 404 TRANSFER_NOT_FOUND → NotFound
// - 401 UNAUTHORIZED → Unauthorized
// - 5xx, 타임아웃, 연결 실패, 그 밖 → Unknown
//
// 원래 HTTP 예외는 로그와 결과에 넣지 않는다 (메시지에 응답 본문이 들어감)
@Slf4j
@RequiredArgsConstructor
public class RestBankTransferClient implements BankTransferClient {

    private static final Set<String> BAD_REQUEST_CODES = Set.of("INVALID_IDEMPOTENCY_KEY", "BAD_REQUEST_DATA");
    private static final String UNAUTHORIZED = "UNAUTHORIZED";
    private static final String IDEMPOTENCY_KEY_REUSED = "IDEMPOTENCY_KEY_REUSED";
    private static final String TRANSFER_NOT_FOUND = "TRANSFER_NOT_FOUND";

    private final BankApi bankApi;
    private final BankProperties properties;

    @Override
    public BankTransferOutcome transfer(BankTransferRequest request) {
        String key = request.idempotencyKey();
        Long amount = toLong(request.amount());
        if (amount == null) {
            return logged(key, "POST", new BankTransferOutcome.ReviewRequired("금액이 원 단위가 아님"));
        }
        BankApi.TransferBody body = new BankApi.TransferBody(
                request.bankCode(), request.accountNo(), request.accountHolder(), amount);

        BankTransferOutcome outcome;
        try {
            BankApi.BankResponse response = bankApi.transfer(properties.apiKey(), key, body);
            outcome = classifyTransferRecord(200, response == null ? null : response.data(), key, amount);
        } catch (RestClientResponseException e) {
            outcome = classifyTransferError(e, key, amount);
        } catch (RestClientException e) {
            outcome = new BankTransferOutcome.Unknown("POST " + e.getClass().getSimpleName());
        }
        return logged(key, "POST", outcome);
    }

    @Override
    public BankTransferOutcome lookup(String idempotencyKey, BigDecimal amount) {
        Long expectedAmount = toLong(amount);
        if (expectedAmount == null) {
            return logged(idempotencyKey, "GET", new BankTransferOutcome.ReviewRequired("금액이 원 단위가 아님"));
        }

        BankTransferOutcome outcome;
        try {
            BankApi.BankResponse response = bankApi.getTransfer(properties.apiKey(), idempotencyKey);
            outcome = classifyLookupRecord(response == null ? null : response.data(), idempotencyKey, expectedAmount);
        } catch (RestClientResponseException e) {
            outcome = classifyLookupError(e);
        } catch (RestClientException e) {
            outcome = new BankTransferOutcome.Unknown("GET " + e.getClass().getSimpleName());
        }
        return logged(idempotencyKey, "GET", outcome);
    }

    // POST 200, 422의 지급 기록
    private static BankTransferOutcome classifyTransferRecord(
            int status, BankApi.TransferData data, String key, long amount) {
        String prefix = "POST " + status + " ";
        Verdict verdict = BankResponseValidator.verify(data, key, amount);
        return switch (verdict) {
            case Verdict.Completed completed when status == 200 -> new BankTransferOutcome.Completed(completed.transferId());
            case Verdict.Failed failed when status == 422 ->
                    new BankTransferOutcome.Failed(failed.transferId(), failed.failureCode());
            case Verdict.Mismatch mismatch -> new BankTransferOutcome.ReviewRequired(prefix + mismatch.reason());
            case Verdict.Incomplete incomplete -> new BankTransferOutcome.Unknown(prefix + incomplete.reason());
            // 200인데 FAILED, 422인데 COMPLETED
            default -> new BankTransferOutcome.Unknown(prefix + "상태 코드와 status가 맞지 않음");
        };
    }

    private static BankTransferOutcome classifyTransferError(RestClientResponseException e, String key, long amount) {
        int status = e.getStatusCode().value();
        BankApi.BankResponse error = readBody(e);
        String code = error == null ? null : error.code();
        if (status == 422) {
            return classifyTransferRecord(422, error == null ? null : error.data(), key, amount);
        }
        String reason = "POST " + status + (code == null ? "" : " " + code);
        // Set.of는 null을 넣어 contains하면 예외라 먼저 확인한다 (code 없는 400은 결과 불명)
        if (status == 400 && code != null && BAD_REQUEST_CODES.contains(code)) {
            return new BankTransferOutcome.ReviewRequired(reason);
        }
        if (status == 401 && UNAUTHORIZED.equals(code)) {
            return new BankTransferOutcome.Unauthorized(reason);
        }
        if (status == 409 && IDEMPOTENCY_KEY_REUSED.equals(code)) {
            return new BankTransferOutcome.ReviewRequired(reason);
        }
        return new BankTransferOutcome.Unknown(reason);
    }

    // GET 200의 지급 기록: 확정이 아니면 모두 사람이 확인한다
    private static BankTransferOutcome classifyLookupRecord(BankApi.TransferData data, String key, long amount) {
        return switch (BankResponseValidator.verify(data, key, amount)) {
            case Verdict.Completed completed -> new BankTransferOutcome.Completed(completed.transferId());
            case Verdict.Failed failed -> new BankTransferOutcome.Failed(failed.transferId(), failed.failureCode());
            case Verdict.Mismatch mismatch -> new BankTransferOutcome.ReviewRequired("GET 200 " + mismatch.reason());
            case Verdict.Incomplete incomplete ->
                    new BankTransferOutcome.ReviewRequired("GET 200 " + incomplete.reason());
        };
    }

    private static BankTransferOutcome classifyLookupError(RestClientResponseException e) {
        int status = e.getStatusCode().value();
        BankApi.BankResponse error = readBody(e);
        String code = error == null ? null : error.code();
        String reason = "GET " + status + (code == null ? "" : " " + code);
        if (status == 404 && TRANSFER_NOT_FOUND.equals(code)) {
            return new BankTransferOutcome.NotFound();
        }
        if (status == 401 && UNAUTHORIZED.equals(code)) {
            return new BankTransferOutcome.Unauthorized(reason);
        }
        return new BankTransferOutcome.Unknown(reason);
    }

    private static Long toLong(BigDecimal amount) {
        try {
            return amount.longValueExact();
        } catch (ArithmeticException e) {
            return null;
        }
    }

    private static BankApi.BankResponse readBody(RestClientResponseException e) {
        try {
            return e.getResponseBodyAs(BankApi.BankResponse.class);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static BankTransferOutcome logged(String key, String method, BankTransferOutcome outcome) {
        switch (outcome) {
            case BankTransferOutcome.Completed completed ->
                    log.info("은행 {} 지급 완료: idempotencyKey={}, transferId={}", method, key, completed.transferId());
            case BankTransferOutcome.Failed failed ->
                    log.info("은행 {} 지급 확정 실패: idempotencyKey={}, failureCode={}", method, key, failed.failureCode());
            case BankTransferOutcome.NotFound notFound ->
                    log.info("은행 {} 지급 기록 없음(404): idempotencyKey={}", method, key);
            case BankTransferOutcome.Unknown unknown ->
                    log.warn("은행 {} 결과 불명: idempotencyKey={}, 사유={}", method, key, unknown.reason());
            case BankTransferOutcome.ReviewRequired review ->
                    log.warn("은행 {} 확인 필요 응답: idempotencyKey={}, 사유={}", method, key, review.reason());
            case BankTransferOutcome.Unauthorized unauthorized ->
                    log.warn("은행 {} 인증 실패: idempotencyKey={}, 사유={}", method, key, unauthorized.reason());
        }
        return outcome;
    }
}
