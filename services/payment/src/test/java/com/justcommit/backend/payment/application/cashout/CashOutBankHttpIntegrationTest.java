package com.justcommit.backend.payment.application.cashout;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.justcommit.backend.common.client.InternalApiClientAutoConfiguration;
import com.justcommit.backend.common.testcontainers.SharedPostgres;
import com.justcommit.backend.payment.application.MemberWalletDepositor;
import com.justcommit.backend.payment.application.recovery.CashOutRecoveryService;
import com.justcommit.backend.payment.client.member.MemberAccount;
import com.justcommit.backend.payment.client.member.MemberAccountClient;
import com.justcommit.backend.payment.config.BankClientConfig;
import com.justcommit.backend.payment.config.CashOutRecoveryConfig;
import com.justcommit.backend.payment.config.ClockConfig;
import com.justcommit.backend.payment.config.JpaAuditingConfig;
import com.justcommit.backend.payment.domain.CashOut;
import com.justcommit.backend.payment.domain.CashOutStatus;
import com.justcommit.backend.payment.domain.RefType;
import com.justcommit.backend.payment.domain.Wallet;
import com.justcommit.backend.payment.infrastructure.bank.BankTransferClient;
import com.justcommit.backend.payment.infrastructure.bank.RestBankTransferClient;
import com.justcommit.backend.payment.infrastructure.crypto.AccountNoCipher;
import com.justcommit.backend.payment.infrastructure.crypto.PaymentKeyCipher;
import com.justcommit.backend.payment.infrastructure.metrics.CashOutMetrics;
import com.justcommit.backend.payment.infrastructure.repository.CashOutRepository;
import com.justcommit.backend.payment.infrastructure.repository.WalletRepository;
import com.justcommit.backend.payment.infrastructure.repository.WalletTransactionRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.http.client.autoconfigure.HttpClientAutoConfiguration;
import org.springframework.boot.http.client.autoconfigure.imperative.ImperativeHttpClientAutoConfiguration;
import org.springframework.boot.http.client.autoconfigure.service.HttpServiceClientPropertiesAutoConfiguration;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.restclient.autoconfigure.RestClientAutoConfiguration;
import org.springframework.boot.restclient.autoconfigure.service.HttpServiceClientAutoConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.justcommit.backend.payment.infrastructure.bank.BankResponses.envelope;
import static com.justcommit.backend.payment.infrastructure.bank.BankResponses.record;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;

// custom.bank.mode=http로 인출 신청을 끝까지 돌린다. 은행 자리는 WireMock, member 계좌 조회는 가짜로 바꾼다
// custom.bank.mode=http로 인출 신청과 결과 불명 복구를 끝까지 돌린다. 은행 자리는 WireMock, member 계좌 조회는 가짜로 바꾼다
// WireMock은 은행의 기록(같은 키는 한 건)을 흉내 내지 않는다. 장애 주입별 상태는 응답을 바꿔 가며 재현한다
@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "custom.bank.mode=http",
        "custom.bank.api-key=test-bank-key",
        "spring.http.serviceclient.bank.base-url=${custom.bank.base-url}",
        "spring.http.serviceclient.bank.connect-timeout=3s",
        "spring.http.serviceclient.bank.read-timeout=5s"})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ImportAutoConfiguration({
        HttpClientAutoConfiguration.class,
        ImperativeHttpClientAutoConfiguration.class,
        HttpServiceClientPropertiesAutoConfiguration.class,
        RestClientAutoConfiguration.class,
        HttpServiceClientAutoConfiguration.class,
        InternalApiClientAutoConfiguration.class})
@Import({JpaAuditingConfig.class, ClockConfig.class, AccountNoCipher.class, PaymentKeyCipher.class,
        CashOutService.class, CashOutFacade.class, BankClientConfig.class, MemberWalletDepositor.class,
        CashOutRecoveryConfig.class, CashOutRecoveryService.class, CashOutMetrics.class, SimpleMeterRegistry.class})
@Testcontainers(disabledWithoutDocker = true)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@ExtendWith(OutputCaptureExtension.class)
class CashOutBankHttpIntegrationTest {

    private static final Long MEMBER_ID = 41L;
    private static final String ACCOUNT_NO = "11122233334444";
    private static final String TRANSFERS = "/api/v1/transfers";
    private static final String SNAPSHOT_BODY = """
            {"bankCode":"004","accountNo":"11122233334444","accountHolder":"홍길동","amount":3000}
            """;

    // 은행 서버(Node)처럼 HTTP/1.1로만 답하게 한다 (RestBankTransferClientTest 참고)
    @RegisterExtension
    static WireMockExtension bank = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().http2PlainDisabled(true))
            .build();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        SharedPostgres.register(registry);
        registry.add("custom.bank.base-url", bank::baseUrl);
    }

    @Autowired CashOutFacade cashOutFacade;
    @Autowired CashOutService cashOutService;
    @Autowired CashOutRecoveryService cashOutRecoveryService;
    @Autowired CashOutRepository cashOutRepository;
    @Autowired WalletRepository walletRepository;
    @Autowired WalletTransactionRepository walletTransactionRepository;
    @Autowired BankTransferClient bankTransferClient;
    @Autowired SimpleMeterRegistry meterRegistry;
    @Autowired JdbcTemplate jdbcTemplate;

    @MockitoBean MemberAccountClient memberAccountClient;

    @BeforeEach
    void setUp() {
        given(memberAccountClient.getAccount(MEMBER_ID)).willReturn(new MemberAccount("004", ACCOUNT_NO, "홍길동"));
        walletRepository.save(Wallet.forMember(MEMBER_ID));
        jdbcTemplate.update("update wallet set balance = 10000 where member_id = ?", MEMBER_ID);
    }

    @AfterEach
    void cleanUp() {
        cashOutRepository.deleteAllInBatch();
        walletTransactionRepository.deleteAllInBatch();
        jdbcTemplate.update("delete from wallet where wallet_type = 'MEMBER'");
    }

    // ===== 지급 요청(POST) =====

    @Test
    @DisplayName("http 모드에서 은행이 200이면 인출 건은 COMPLETED, Idempotency-Key는 인출 건 ID")
    void completesWhenBankSucceeds() {
        assertThat(bankTransferClient).isInstanceOf(RestBankTransferClient.class);
        stubPostRecord(200, null, "COMPLETED", null, null);

        CashOutResult result = request();

        assertThat(result.status()).isEqualTo(CashOutStatus.COMPLETED);
        assertThat(balance()).isEqualByComparingTo("7000");
        bank.verify(1, postRequestedFor(urlPathEqualTo(TRANSFERS))
                .withHeader("Idempotency-Key", equalTo(String.valueOf(result.cashOutId()))));
    }

    @ParameterizedTest(name = "422 {0}")
    @CsvSource({"INVALID_ACCOUNT", "ACCOUNT_HOLDER_MISMATCH"})
    @DisplayName("끝자리 0000, 8888(422 확정 실패) → FAILED, 잔액 복원, CASH_OUT_RESTORE 1행")
    void definiteFailureRestores(String failureCode) {
        stubPostRecord(422, failureCode, "FAILED", failureCode, null);

        CashOutResult result = request();

        assertThat(result.status()).isEqualTo(CashOutStatus.FAILED);
        assertFailedAndRestored(result.cashOutId(), failureCode);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"idempotencyKey", "amount"})
    @DisplayName("422인데 idempotencyKey 또는 amount가 요청과 다르면 REVIEW_REQUIRED, 잔액 그대로, 복원 원장 행 없음")
    void failureMismatchNeedsReview(String field, CapturedOutput output) {
        stubPostWithKey(422, "INVALID_ACCOUNT", "FAILED", "INVALID_ACCOUNT",
                "idempotencyKey".equals(field) ? "999999" : null, "amount".equals(field) ? 1L : 3000L);

        CashOutResult result = request();

        assertReviewRequired(result.cashOutId(), "POST 422 " + field + " 불일치");
        assertThat(output).contains("REVIEW_REQUIRED").doesNotContain(ACCOUNT_NO);
    }

    @ParameterizedTest(name = "{0} 누락")
    @CsvSource({"transferId", "status"})
    @DisplayName("422인데 transferId 또는 status가 없으면 PENDING 유지 후 GET으로 확정")
    void incompleteFailureResolvedByLookup(String missing) {
        stubPostWithKey(422, "INVALID_ACCOUNT", "status".equals(missing) ? null : "FAILED", "INVALID_ACCOUNT",
                null, 3000L, "transferId".equals(missing));

        CashOutResult result = request();
        assertThat(result.status()).isEqualTo(CashOutStatus.PENDING);

        stubGet(result.cashOutId(), 200, null, "FAILED", "INVALID_ACCOUNT");
        recover(result.cashOutId());

        assertFailedAndRestored(result.cashOutId(), "INVALID_ACCOUNT");
    }

    @Test
    @DisplayName("failureCode 없는 422는 PENDING 유지")
    void failureWithoutCodeStaysPending() {
        stubPostWithKey(422, null, "FAILED", null, null, 3000L);

        CashOutResult result = request();

        assertThat(result.status()).isEqualTo(CashOutStatus.PENDING);
        assertThat(balance()).isEqualByComparingTo("7000");
        assertThat(walletTransactionRepository.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("200인데 필수값(transferId)이 없으면 PENDING 유지 후 GET으로 COMPLETED")
    void incompleteSuccessResolvedByLookup() {
        stubPostWithKey(200, null, "COMPLETED", null, null, 3000L, true);

        CashOutResult result = request();
        assertThat(result.status()).isEqualTo(CashOutStatus.PENDING);

        stubGet(result.cashOutId(), 200, null, "COMPLETED", null);
        recover(result.cashOutId());

        assertThat(status(result.cashOutId())).isEqualTo(CashOutStatus.COMPLETED);
        assertThat(balance()).isEqualByComparingTo("7000");
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "400, INVALID_IDEMPOTENCY_KEY",
            "400, BAD_REQUEST_DATA",
            "409, IDEMPOTENCY_KEY_REUSED"
    })
    @DisplayName("POST 400, 409 → REVIEW_REQUIRED, 잔액 그대로")
    void requestErrorNeedsReview(int status, String code) {
        bank.stubFor(post(TRANSFERS).willReturn(json(status, envelope(status, code, null))));

        CashOutResult result = request();

        assertReviewRequired(result.cashOutId(), "POST " + status + " " + code);
    }

    @Test
    @DisplayName("신청 직후 POST 401 → PENDING 유지, last_error와 지표를 남기고 5분 뒤 복구 스케줄러가 조회")
    void requestUnauthorizedStaysPending(CapturedOutput output) {
        double before = unauthorizedCount();
        bank.stubFor(post(TRANSFERS).willReturn(json(401, envelope(401, "UNAUTHORIZED", null))));

        CashOutResult result = request();

        assertThat(result.status()).isEqualTo(CashOutStatus.PENDING);
        assertAuthErrorDeferred(result.cashOutId(), "POST 401 UNAUTHORIZED", 0);
        assertThat(unauthorizedCount() - before).isEqualTo(1.0);
        assertThat(output).contains("은행 인증 실패(401)").doesNotContain(ACCOUNT_NO);
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"idempotencyKey", "amount"})
    @DisplayName("POST 200인데 idempotencyKey 또는 amount가 다르면 REVIEW_REQUIRED, 잔액 그대로")
    void successMismatchNeedsReview(String field) {
        stubPostWithKey(200, null, "COMPLETED", null,
                "idempotencyKey".equals(field) ? "999999" : null, "amount".equals(field) ? 1L : 3000L);

        CashOutResult result = request();

        assertReviewRequired(result.cashOutId(), "POST 200 " + field + " 불일치");
    }

    // ===== 결과 불명 복구 =====

    @Test
    @DisplayName("끝자리 9999(처리 후 응답 유실): 신청은 PENDING → 복구 GET으로 COMPLETED, 은행 지급 요청 1건")
    void lostResponseRecoveredByLookup() {
        bank.stubFor(post(TRANSFERS).willReturn(json(200, envelope(200, null,
                record("tr-1", "0", "COMPLETED", null, 3000L))).withFixedDelay(6_000)));

        CashOutResult result = request();
        assertThat(result.status()).isEqualTo(CashOutStatus.PENDING);

        stubGet(result.cashOutId(), 200, null, "COMPLETED", null);
        recover(result.cashOutId());

        assertThat(status(result.cashOutId())).isEqualTo(CashOutStatus.COMPLETED);
        assertThat(balance()).isEqualByComparingTo("7000");
        bank.verify(1, postRequestedFor(urlPathEqualTo(TRANSFERS)));
        bank.verify(1, getRequestedFor(urlPathEqualTo(TRANSFERS + "/" + result.cashOutId())));
    }

    @Test
    @DisplayName("FAULT_MODE=error(500, 처리 전 실패): PENDING → GET 404 → 같은 키와 신청 시점 스냅샷으로 재지급 → COMPLETED")
    void serverErrorRecoveredByRetransfer() {
        bank.stubFor(post(TRANSFERS).willReturn(json(500, envelope(500, "INTERNAL_ERROR", null))));

        CashOutResult result = request();
        assertThat(result.status()).isEqualTo(CashOutStatus.PENDING);

        // 장애 해제: 은행에 기록이 없으므로 GET은 404, 재지급은 처음 처리
        stubGet404(result.cashOutId());
        stubPostWithKey(200, null, "COMPLETED", null, null, 3000L);
        recover(result.cashOutId());

        assertThat(status(result.cashOutId())).isEqualTo(CashOutStatus.COMPLETED);
        assertThat(balance()).isEqualByComparingTo("7000");
        assertRetransferMatchesSnapshot(result.cashOutId());
    }

    @Test
    @DisplayName("FAULT_MODE=slow(503 지연, 처리 전 타임아웃): PENDING → GET 404 → 같은 키 재지급 → COMPLETED")
    void slowErrorRecoveredByRetransfer() {
        bank.stubFor(post(TRANSFERS).willReturn(json(503, envelope(503, "SERVICE_UNAVAILABLE", null))
                .withFixedDelay(6_000)));

        CashOutResult result = request();
        assertThat(result.status()).isEqualTo(CashOutStatus.PENDING);

        stubGet404(result.cashOutId());
        stubPostWithKey(200, null, "COMPLETED", null, null, 3000L);
        recover(result.cashOutId());

        assertThat(status(result.cashOutId())).isEqualTo(CashOutStatus.COMPLETED);
        assertRetransferMatchesSnapshot(result.cashOutId());
    }

    @Test
    @DisplayName("복구 GET 200 FAILED → FAILED, 잔액 복원, CASH_OUT_RESTORE 1행")
    void lookupFailureRestores() {
        CashOutResult result = pendingAfterServerError();

        stubGet(result.cashOutId(), 200, null, "FAILED", "ACCOUNT_HOLDER_MISMATCH");
        recover(result.cashOutId());

        assertFailedAndRestored(result.cashOutId(), "ACCOUNT_HOLDER_MISMATCH");
    }

    // ===== 은행 401 =====

    @Test
    @DisplayName("복구 GET 401이 최대 횟수보다 많이 반복돼도 PENDING 유지, 횟수 그대로, 키가 정상이 되면 SQL 없이 재지급으로 COMPLETED")
    void repeatedUnauthorizedThenRecovers() {
        CashOutResult result = pendingAfterServerError();
        double before = unauthorizedCount();
        bank.stubFor(get(TRANSFERS + "/" + result.cashOutId())
                .willReturn(json(401, envelope(401, "UNAUTHORIZED", null))));

        for (int i = 0; i < 7; i++) {
            recover(result.cashOutId());
            assertAuthErrorDeferred(result.cashOutId(), "GET 401 UNAUTHORIZED", 0);
        }
        assertThat(unauthorizedCount() - before).isEqualTo(7.0);
        assertThat(balance()).isEqualByComparingTo("7000");
        bank.verify(1, postRequestedFor(urlPathEqualTo(TRANSFERS)));

        // 키를 고친 뒤: 은행에 기록이 없으므로 GET 404 → 같은 키와 스냅샷으로 재지급
        stubGet404(result.cashOutId());
        stubPostWithKey(200, null, "COMPLETED", null, null, 3000L);
        recover(result.cashOutId());

        assertThat(status(result.cashOutId())).isEqualTo(CashOutStatus.COMPLETED);
        assertRetransferMatchesSnapshot(result.cashOutId());
    }

    @Test
    @DisplayName("재지급 POST가 401이면 PENDING 유지, 횟수 그대로, 5분 뒤 다시")
    void retransferUnauthorizedStaysPending() {
        CashOutResult result = pendingAfterServerError();
        stubGet404(result.cashOutId());
        bank.stubFor(post(TRANSFERS).willReturn(json(401, envelope(401, "UNAUTHORIZED", null))));

        recover(result.cashOutId());

        assertAuthErrorDeferred(result.cashOutId(), "POST 401 UNAUTHORIZED", 0);
    }

    @Test
    @DisplayName("마지막 확보에서 401이면 그 확보를 세지 않아 REVIEW_REQUIRED로 가지 않고, 다음 확보가 다시 마지막 조회")
    void unauthorizedAtLastAttemptDoesNotConsume() {
        CashOutResult result = pendingAfterServerError();
        jdbcTemplate.update("update cash_out set attempt_count = 4 where id = ?", result.cashOutId());
        bank.stubFor(get(TRANSFERS + "/" + result.cashOutId())
                .willReturn(json(401, envelope(401, "UNAUTHORIZED", null))));

        recover(result.cashOutId());
        assertAuthErrorDeferred(result.cashOutId(), "GET 401 UNAUTHORIZED", 4);

        stubGet404(result.cashOutId());
        recover(result.cashOutId());

        assertReviewRequired(result.cashOutId(), "GET 404 TRANSFER_NOT_FOUND, 자동 복구 한도 도달(확보 5회)");
        bank.verify(1, postRequestedFor(urlPathEqualTo(TRANSFERS)));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"idempotencyKey", "amount"})
    @DisplayName("복구 GET 200인데 idempotencyKey 또는 amount가 다르면 REVIEW_REQUIRED, 잔액 그대로")
    void lookupMismatchNeedsReview(String field) {
        CashOutResult result = pendingAfterServerError();

        String key = "idempotencyKey".equals(field) ? "999999" : String.valueOf(result.cashOutId());
        long amount = "amount".equals(field) ? 1L : 3000L;
        bank.stubFor(get(TRANSFERS + "/" + result.cashOutId()).willReturn(json(200, envelope(200, null,
                record("tr-1", key, "COMPLETED", null, amount)))));
        recover(result.cashOutId());

        assertReviewRequired(result.cashOutId(), "GET 200 " + field + " 불일치");
    }

    @Test
    @DisplayName("복구 GET이 5xx면 PENDING 유지, 다음 확보 시각을 미루고 횟수만 오른다")
    void lookupServerErrorDefers() {
        CashOutResult result = pendingAfterServerError();

        bank.stubFor(get(TRANSFERS + "/" + result.cashOutId())
                .willReturn(json(503, envelope(503, "SERVICE_UNAVAILABLE", null))));
        recover(result.cashOutId());

        CashOut cashOut = cashOutRepository.findById(result.cashOutId()).orElseThrow();
        assertThat(cashOut.getStatus()).isEqualTo(CashOutStatus.PENDING);
        assertThat(cashOut.getAttemptCount()).isEqualTo(1);
        assertNextAttemptIn(cashOut, Duration.ofMinutes(1));
        assertThat(cashOut.getLastError()).isEqualTo("GET 503 SERVICE_UNAVAILABLE");
        assertThat(balance()).isEqualByComparingTo("7000");
    }

    // ===== 자동 복구 한도 =====

    @Test
    @DisplayName("결과 불명이 이어지면 1분, 5분, 15분, 30분 뒤로 미루고 5번째 확보에서 REVIEW_REQUIRED")
    void backoffThenReviewAtMaxAttempts() {
        CashOutResult result = pendingAfterServerError();
        bank.stubFor(get(TRANSFERS + "/" + result.cashOutId())
                .willReturn(json(503, envelope(503, "SERVICE_UNAVAILABLE", null))));
        Duration[] delays = {Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(15), Duration.ofMinutes(30)};

        for (int attempt = 1; attempt <= 4; attempt++) {
            recover(result.cashOutId());
            CashOut cashOut = cashOutRepository.findById(result.cashOutId()).orElseThrow();
            assertThat(cashOut.getStatus()).isEqualTo(CashOutStatus.PENDING);
            assertThat(cashOut.getAttemptCount()).isEqualTo(attempt);
            assertNextAttemptIn(cashOut, delays[attempt - 1]);
        }
        recover(result.cashOutId());

        assertReviewRequired(result.cashOutId(), "GET 503 SERVICE_UNAVAILABLE, 자동 복구 한도 도달(확보 5회)");
    }

    @Test
    @DisplayName("4번째 확보까지는 GET 404면 재지급한다 (한도 경계)")
    void retransferBeforeMaxAttempts() {
        CashOutResult result = pendingAfterServerError();
        jdbcTemplate.update("update cash_out set attempt_count = 3 where id = ?", result.cashOutId());

        stubGet404(result.cashOutId());
        stubPostWithKey(200, null, "COMPLETED", null, null, 3000L);
        recover(result.cashOutId());

        assertThat(status(result.cashOutId())).isEqualTo(CashOutStatus.COMPLETED);
        assertRetransferMatchesSnapshot(result.cashOutId());
    }

    @Test
    @DisplayName("5번째(마지막) 확보에서 GET 404면 재지급하지 않고 REVIEW_REQUIRED")
    void notFoundAtMaxAttemptsDoesNotRetransfer() {
        CashOutResult result = pendingAfterServerError();
        jdbcTemplate.update("update cash_out set attempt_count = 4 where id = ?", result.cashOutId());

        stubGet404(result.cashOutId());
        recover(result.cashOutId());

        assertReviewRequired(result.cashOutId(), "GET 404 TRANSFER_NOT_FOUND, 자동 복구 한도 도달(확보 5회)");
        bank.verify(1, postRequestedFor(urlPathEqualTo(TRANSFERS)));
    }

    @Test
    @DisplayName("신청한 지 오래돼도 시간으로는 포기하지 않는다: 확보 횟수가 남았으면 GET 404에 재지급")
    void noTimeLimit() {
        CashOutResult result = pendingAfterServerError();
        jdbcTemplate.update("update cash_out set requested_at = ? where id = ?",
                LocalDateTime.now().minusDays(1), result.cashOutId());

        stubGet404(result.cashOutId());
        stubPostWithKey(200, null, "COMPLETED", null, null, 3000L);
        recover(result.cashOutId());

        assertThat(status(result.cashOutId())).isEqualTo(CashOutStatus.COMPLETED);
    }

    @Test
    @DisplayName("한도에 이르렀어도 마지막 GET이 COMPLETED면 COMPLETED로 확정")
    void maxAttemptsStillConfirmsCompleted() {
        CashOutResult result = pendingAfterServerError();
        jdbcTemplate.update("update cash_out set attempt_count = 4 where id = ?", result.cashOutId());

        stubGet(result.cashOutId(), 200, null, "COMPLETED", null);
        recover(result.cashOutId());

        assertThat(status(result.cashOutId())).isEqualTo(CashOutStatus.COMPLETED);
    }

    // ===== 경합, 처리권 =====

    @Test
    @DisplayName("신청 직후(유예 30초 안)에는 복구 스케줄러가 인출 건을 집지 않는다")
    void schedulerSkipsDuringGracePeriod() {
        CashOutResult result = pendingAfterServerError();

        assertThat(cashOutRecoveryService.recoverDue()).isZero();
        assertThat(status(result.cashOutId())).isEqualTo(CashOutStatus.PENDING);
        bank.verify(0, getRequestedFor(urlPathEqualTo(TRANSFERS + "/" + result.cashOutId())));
    }

    @Test
    @DisplayName("GET 404를 기다리는 사이 다른 인스턴스가 다시 확보하면 재지급하지 않는다")
    void noRetransferAfterLosingLease() throws Exception {
        CashOutResult result = pendingAfterServerError();
        bank.stubFor(get(TRANSFERS + "/" + result.cashOutId())
                .willReturn(json(404, envelope(404, "TRANSFER_NOT_FOUND", null)).withFixedDelay(1_000)));
        makeDue(result.cashOutId());

        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
        try {
            // 첫 작업자가 GET 응답을 기다리는 동안 임대가 끝나 다른 인스턴스가 다시 확보한 상황
            executor.schedule(() -> jdbcTemplate.update(
                    "update cash_out set attempt_count = attempt_count + 1, next_attempt_at = ? where id = ?",
                    LocalDateTime.now().plusMinutes(1), result.cashOutId()), 300, TimeUnit.MILLISECONDS);
            cashOutRecoveryService.recoverDue();
        } finally {
            executor.shutdownNow();
        }

        assertThat(status(result.cashOutId())).isEqualTo(CashOutStatus.PENDING);
        bank.verify(1, postRequestedFor(urlPathEqualTo(TRANSFERS)));
    }

    @Test
    @DisplayName("확보할 때와 횟수나 임대 값이 달라진 이전 작업자는 보류, REVIEW_REQUIRED를 반영하지 못한다")
    void staleWorkerCannotDeferOrReview() {
        CashOutResult result = pendingAfterServerError();
        makeDue(result.cashOutId());
        var target = cashOutService.claimNextRecoveryTarget().orElseThrow();
        // 다른 인스턴스가 다시 확보함
        jdbcTemplate.update("update cash_out set attempt_count = attempt_count + 1, next_attempt_at = ? where id = ?",
                LocalDateTime.now().plusMinutes(1), result.cashOutId());

        assertThat(cashOutService.holdsLease(target)).isFalse();
        assertThat(cashOutService.deferRecovery(target, "GET 500")).isFalse();
        assertThat(cashOutService.deferAfterAuthError(target, "GET 401 UNAUTHORIZED")).isFalse();
        assertThat(cashOutService.markReviewRequired(target, "GET 409")).isFalse();
        assertThat(status(result.cashOutId())).isEqualTo(CashOutStatus.PENDING);
    }

    // ===== 도움 =====

    private CashOutResult request() {
        return cashOutFacade.requestCashOut(MEMBER_ID, "key-1", new BigDecimal("3000"));
    }

    // 처리 전 실패(500)로 PENDING이 된 인출 건
    private CashOutResult pendingAfterServerError() {
        bank.stubFor(post(TRANSFERS).willReturn(json(500, envelope(500, "INTERNAL_ERROR", null))));
        CashOutResult result = request();
        assertThat(result.status()).isEqualTo(CashOutStatus.PENDING);
        return result;
    }

    // 유예가 끝난 것처럼 다음 확보 시각을 지난 시각으로 바꾸고 복구를 한 번 돌린다
    private void recover(Long cashOutId) {
        makeDue(cashOutId);
        assertThat(cashOutRecoveryService.recoverDue()).isEqualTo(1);
    }

    private void makeDue(Long cashOutId) {
        jdbcTemplate.update("update cash_out set next_attempt_at = ? where id = ?",
                LocalDateTime.now().minusSeconds(1), cashOutId);
    }

    // 응답의 idempotencyKey는 신청 전에 인출 건 ID를 알 수 없어 요청 Idempotency-Key 헤더를 그대로 돌려준다
    private static void stubPostRecord(int status, String code, String recordStatus, String failureCode, Long amount) {
        stubPostWithKey(status, code, recordStatus, failureCode, null, amount == null ? 3000L : amount);
    }

    private static void stubPostWithKey(int status, String code, String recordStatus, String failureCode,
                                        String key, long amount) {
        stubPostWithKey(status, code, recordStatus, failureCode, key, amount, false);
    }

    // key가 null이면 응답의 idempotencyKey = 요청 Idempotency-Key 헤더 (응답 템플릿)
    private static void stubPostWithKey(int status, String code, String recordStatus, String failureCode,
                                        String key, long amount, boolean withoutTransferId) {
        String data = record(withoutTransferId ? null : "tr-1",
                key == null ? "{{request.headers.[Idempotency-Key]}}" : key, recordStatus, failureCode, amount);
        bank.stubFor(post(TRANSFERS).willReturn(json(status, envelope(status, code, data))
                .withTransformers("response-template")));
    }

    private static void stubGet(Long cashOutId, int status, String code, String recordStatus, String failureCode) {
        bank.stubFor(get(TRANSFERS + "/" + cashOutId).willReturn(json(status, envelope(status, code,
                record("tr-1", String.valueOf(cashOutId), recordStatus, failureCode, 3000L)))));
    }

    private static void stubGet404(Long cashOutId) {
        bank.stubFor(get(TRANSFERS + "/" + cashOutId).willReturn(json(404, envelope(404, "TRANSFER_NOT_FOUND", null))));
    }

    private static com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder json(int status, String body) {
        return aResponse().withStatus(status).withHeader("Content-Type", "application/json").withBody(body);
    }

    // 처음 지급과 재지급 모두 같은 키(인출 건 ID)와 신청 시점 스냅샷 본문 (은행의 본문 해시가 같아야 409가 나지 않음)
    private static void assertRetransferMatchesSnapshot(Long cashOutId) {
        bank.verify(2, postRequestedFor(urlPathEqualTo(TRANSFERS))
                .withHeader("Idempotency-Key", equalTo(String.valueOf(cashOutId)))
                .withRequestBody(equalToJson(SNAPSHOT_BODY)));
    }

    private void assertFailedAndRestored(Long cashOutId, String failureCode) {
        CashOut cashOut = cashOutRepository.findById(cashOutId).orElseThrow();
        assertThat(cashOut.getStatus()).isEqualTo(CashOutStatus.FAILED);
        assertThat(cashOut.getLastError()).isEqualTo(failureCode);
        assertThat(balance()).isEqualByComparingTo("10000");
        assertThat(walletTransactionRepository.findByWallet_IdAndRefTypeAndRefId(
                cashOut.getWalletId(), RefType.CASH_OUT_RESTORE, cashOutId)).isPresent();
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from wallet_transaction where ref_type = 'CASH_OUT_RESTORE'", Integer.class))
                .isEqualTo(1);
    }

    private void assertReviewRequired(Long cashOutId, String lastError) {
        CashOut cashOut = cashOutRepository.findById(cashOutId).orElseThrow();
        assertThat(cashOut.getStatus()).isEqualTo(CashOutStatus.REVIEW_REQUIRED);
        assertThat(cashOut.getLastError()).isEqualTo(lastError).doesNotContain(ACCOUNT_NO);
        assertThat(cashOut.getNextAttemptAt()).isNull();
        assertThat(balance()).isEqualByComparingTo("7000");
        assertThat(walletTransactionRepository.count()).isEqualTo(1);
    }

    // 401: PENDING 유지, 횟수는 확보 전 값, 5분 뒤 다시, 잔액 그대로
    private void assertAuthErrorDeferred(Long cashOutId, String lastError, int attemptCount) {
        CashOut cashOut = cashOutRepository.findById(cashOutId).orElseThrow();
        assertThat(cashOut.getStatus()).isEqualTo(CashOutStatus.PENDING);
        assertThat(cashOut.getLastError()).isEqualTo(lastError);
        assertThat(cashOut.getAttemptCount()).isEqualTo(attemptCount);
        assertNextAttemptIn(cashOut, Duration.ofMinutes(5));
        assertThat(balance()).isEqualByComparingTo("7000");
    }

    // 다음 확보 시각이 지금 + delay 근처인지 (반영과 확인 사이 시간을 감안)
    private static void assertNextAttemptIn(CashOut cashOut, Duration delay) {
        LocalDateTime expected = LocalDateTime.now().plus(delay);
        assertThat(cashOut.getNextAttemptAt()).isBetween(expected.minusSeconds(15), expected.plusSeconds(1));
    }

    private CashOutStatus status(Long cashOutId) {
        return cashOutRepository.findById(cashOutId).orElseThrow().getStatus();
    }

    private double unauthorizedCount() {
        return meterRegistry.counter("payment.bank.unauthorized").count();
    }

    private BigDecimal balance() {
        return walletRepository.findByMemberId(MEMBER_ID).orElseThrow().getBalance();
    }
}
