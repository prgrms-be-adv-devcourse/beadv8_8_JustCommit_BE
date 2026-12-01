package com.justcommit.backend.payment.infrastructure.bank;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.justcommit.backend.common.client.InternalApiClientAutoConfiguration;
import com.justcommit.backend.payment.config.BankClientConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.http.client.autoconfigure.HttpClientAutoConfiguration;
import org.springframework.boot.http.client.autoconfigure.imperative.ImperativeHttpClientAutoConfiguration;
import org.springframework.boot.http.client.autoconfigure.service.HttpServiceClientPropertiesAutoConfiguration;
import org.springframework.boot.restclient.autoconfigure.RestClientAutoConfiguration;
import org.springframework.boot.restclient.autoconfigure.service.HttpServiceClientAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.math.BigDecimal;
import java.util.function.Consumer;

import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.justcommit.backend.payment.infrastructure.bank.BankResponses.envelope;
import static com.justcommit.backend.payment.infrastructure.bank.BankResponses.record;
import static org.assertj.core.api.Assertions.assertThat;

// 은행 지급, 조회를 실제 그룹 설정(bank)으로 보내고, 은행 자리의 WireMock이 받은 요청과 응답별 결과 구분을 확인한다
// 내부 API 그룹(internal-member)도 켜 두고, 은행 요청에 내부 키가 붙지 않는지 본다
@ExtendWith(OutputCaptureExtension.class)
class RestBankTransferClientTest {

    private static final String TRANSFERS = "/api/v1/transfers";
    private static final String TRANSFER_15 = "/api/v1/transfers/15";
    private static final String BANK_KEY = "test-bank-key";
    private static final String INTERNAL_KEY = "test-internal-key";
    private static final String ACCOUNT_NO = "11122233334444";
    private static final BankTransferRequest REQUEST =
            new BankTransferRequest("15", "004", ACCOUNT_NO, "홍길동", new BigDecimal("35000"));

    // 은행 서버(Node)는 h2c 업그레이드를 무시하고 HTTP/1.1로 답한다. WireMock(Jetty)은 업그레이드를 받아 POST 응답이 끊기므로 끈다
    @RegisterExtension
    static WireMockExtension bank = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().http2PlainDisabled(true))
            .build();

    @Test
    @DisplayName("POST 200 + 검증 통과면 Completed. X-Api-Key와 Idempotency-Key, 본문 4칸을 보내며 내부 키는 보내지 않는다")
    void transfers() {
        bank.stubFor(post(TRANSFERS).willReturn(okJson(envelope(200, null,
                record("tr-1", "15", "COMPLETED", null, 35000L)))));

        run(client -> assertThat(client.transfer(REQUEST)).isEqualTo(new BankTransferOutcome.Completed("tr-1")));

        bank.verify(1, postRequestedFor(urlPathEqualTo(TRANSFERS))
                .withHeader("X-Api-Key", equalTo(BANK_KEY))
                .withHeader("Idempotency-Key", equalTo("15"))
                .withHeader("X-Internal-Key", absent())
                .withRequestBody(equalToJson("""
                        {"bankCode":"004","accountNo":"11122233334444","accountHolder":"홍길동","amount":35000}
                        """)));
    }

    @ParameterizedTest(name = "422 {0}")
    @CsvSource({"INVALID_ACCOUNT", "ACCOUNT_HOLDER_MISMATCH"})
    @DisplayName("POST 422 + 검증 통과면 Failed(failureCode)")
    void failsDefinitely(String failureCode) {
        stubPost(422, failureCode, record("tr-1", "15", "FAILED", failureCode, 35000L));

        run(client -> assertThat(client.transfer(REQUEST))
                .isEqualTo(new BankTransferOutcome.Failed("tr-1", failureCode)));
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "400, INVALID_IDEMPOTENCY_KEY",
            "400, BAD_REQUEST_DATA",
            "409, IDEMPOTENCY_KEY_REUSED"
    })
    @DisplayName("POST 400, 409는 ReviewRequired. 계좌번호 원문은 남기지 않는다")
    void reviewRequiredOnRequestError(int status, String code, CapturedOutput output) {
        stubPost(status, code, null);

        run(client -> assertThat(client.transfer(REQUEST))
                .isEqualTo(new BankTransferOutcome.ReviewRequired("POST " + status + " " + code)));
        assertThat(output).doesNotContain(ACCOUNT_NO);
    }

    @Test
    @DisplayName("POST 401 UNAUTHORIZED는 Unauthorized")
    void unauthorizedOnTransfer() {
        stubPost(401, "UNAUTHORIZED", null);

        run(client -> assertThat(client.transfer(REQUEST))
                .isEqualTo(new BankTransferOutcome.Unauthorized("POST 401 UNAUTHORIZED")));
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({
            "500, INTERNAL_ERROR",
            "503, SERVICE_UNAVAILABLE",
            "404, NOT_FOUND",
            "400, SOMETHING_ELSE",
            "401, OTHER"
    })
    @DisplayName("POST 5xx와 표에 없는 응답은 Unknown")
    void unknownOnOtherResponse(int status, String code) {
        stubPost(status, code, null);

        run(client -> assertThat(client.transfer(REQUEST))
                .isEqualTo(new BankTransferOutcome.Unknown("POST " + status + " " + code)));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "200 idempotencyKey 불일치 | 200 | tr-1 | 16 | COMPLETED | | 35000",
            "200 amount 불일치 | 200 | tr-1 | 15 | COMPLETED | | 35001",
            "422 idempotencyKey 불일치 | 422 | tr-1 | 16 | FAILED | INVALID_ACCOUNT | 35000",
            "422 amount 불일치 | 422 | tr-1 | 15 | FAILED | INVALID_ACCOUNT | 1"
    })
    @DisplayName("POST 200, 422인데 idempotencyKey, amount가 요청과 다르면 ReviewRequired")
    void reviewRequiredOnMismatch(String name, int status, String transferId, String key, String recordStatus,
                                  String failureCode, Long amount) {
        stubPost(status, failureCode, record(transferId, key, recordStatus, failureCode, amount));

        run(client -> assertThat(client.transfer(REQUEST)).isInstanceOf(BankTransferOutcome.ReviewRequired.class));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "200 transferId 누락 | 200 | | 15 | COMPLETED | | 35000",
            "200 status 누락 | 200 | tr-1 | 15 | | | 35000",
            "200 amount 누락 | 200 | tr-1 | 15 | COMPLETED | |",
            "200인데 FAILED | 200 | tr-1 | 15 | FAILED | INVALID_ACCOUNT | 35000",
            "422 transferId 누락 | 422 | | 15 | FAILED | INVALID_ACCOUNT | 35000",
            "422 status 누락 | 422 | tr-1 | 15 | | INVALID_ACCOUNT | 35000",
            "422 failureCode 누락 | 422 | tr-1 | 15 | FAILED | | 35000",
            "422 알 수 없는 failureCode | 422 | tr-1 | 15 | FAILED | ACCOUNT_FROZEN | 35000",
            "422인데 COMPLETED | 422 | tr-1 | 15 | COMPLETED | | 35000"
    })
    @DisplayName("POST 200, 422인데 필수값 누락, 알 수 없는 failureCode, 상태 코드와 다른 status면 Unknown")
    void unknownOnIncompleteRecord(String name, int status, String transferId, String key, String recordStatus,
                                   String failureCode, Long amount) {
        stubPost(status, failureCode, record(transferId, key, recordStatus, failureCode, amount));

        run(client -> assertThat(client.transfer(REQUEST)).isInstanceOf(BankTransferOutcome.Unknown.class));
    }

    @Test
    @DisplayName("POST 200인데 data가 없거나 422인데 data가 없으면 Unknown")
    void unknownWithoutData() {
        bank.stubFor(post(TRANSFERS).willReturn(okJson("""
                {"status":200,"message":"ok"}
                """)));
        run(client -> assertThat(client.transfer(REQUEST)).isInstanceOf(BankTransferOutcome.Unknown.class));

        stubPost(422, "INVALID_ACCOUNT", null);
        run(client -> assertThat(client.transfer(REQUEST)).isInstanceOf(BankTransferOutcome.Unknown.class));
    }

    @Test
    @DisplayName("POST 400인데 본문에 code가 없거나 본문을 읽을 수 없으면 예외 없이 Unknown")
    void unknownOnBadRequestWithoutCode() {
        stubPost(400, null, null);
        run(client -> assertThat(client.transfer(REQUEST))
                .isEqualTo(new BankTransferOutcome.Unknown("POST 400")));

        bank.stubFor(post(TRANSFERS).willReturn(aResponse().withStatus(400)
                .withHeader("Content-Type", "text/html")
                .withBody("<html>Bad Request</html>")));
        run(client -> assertThat(client.transfer(REQUEST))
                .isEqualTo(new BankTransferOutcome.Unknown("POST 400")));
    }

    @Test
    @DisplayName("POST 응답이 5초(read-timeout)를 넘으면 Unknown")
    void unknownOnReadTimeout(CapturedOutput output) {
        bank.stubFor(post(TRANSFERS).willReturn(okJson(envelope(200, null,
                record("tr-1", "15", "COMPLETED", null, 35000L))).withFixedDelay(6_000)));

        run(client -> assertThat(client.transfer(REQUEST)).isInstanceOf(BankTransferOutcome.Unknown.class));
        assertThat(output).contains("결과 불명").doesNotContain(ACCOUNT_NO);
    }

    @Test
    @DisplayName("연결할 수 없으면 POST, GET 모두 Unknown")
    void unknownOnConnectionRefused() {
        new ApplicationContextRunner()
                .withConfiguration(autoConfigurations())
                .withUserConfiguration(BankClientConfig.class)
                .withPropertyValues(properties("http://localhost:1"))
                .run(context -> {
                    BankTransferClient client = context.getBean(BankTransferClient.class);
                    assertThat(client.transfer(REQUEST)).isInstanceOf(BankTransferOutcome.Unknown.class);
                    assertThat(client.lookup("15", new BigDecimal("35000")))
                            .isInstanceOf(BankTransferOutcome.Unknown.class);
                });
    }

    @Test
    @DisplayName("금액에 소수가 있으면 은행을 부르지 않고 ReviewRequired")
    void reviewRequiredOnFractionalAmount() {
        BankTransferRequest fractional =
                new BankTransferRequest("15", "004", ACCOUNT_NO, "홍길동", new BigDecimal("35000.5"));

        run(client -> assertThat(client.transfer(fractional)).isInstanceOf(BankTransferOutcome.ReviewRequired.class));
        bank.verify(0, postRequestedFor(urlPathEqualTo(TRANSFERS)));
    }

    // ===== 지급 조회 =====

    @Test
    @DisplayName("GET 200 COMPLETED + 검증 통과면 Completed. X-Api-Key를 보내고 경로에 멱등 키를 넣는다")
    void lookupCompleted() {
        bank.stubFor(get(TRANSFER_15).willReturn(okJson(envelope(200, null,
                record("tr-1", "15", "COMPLETED", null, 35000L)))));

        run(client -> assertThat(client.lookup("15", new BigDecimal("35000")))
                .isEqualTo(new BankTransferOutcome.Completed("tr-1")));
        bank.verify(1, getRequestedFor(urlPathEqualTo(TRANSFER_15))
                .withHeader("X-Api-Key", equalTo(BANK_KEY))
                .withHeader("X-Internal-Key", absent()));
    }

    @Test
    @DisplayName("GET 200 FAILED + 알려진 failureCode면 Failed")
    void lookupFailed() {
        bank.stubFor(get(TRANSFER_15).willReturn(okJson(envelope(200, null,
                record("tr-1", "15", "FAILED", "ACCOUNT_HOLDER_MISMATCH", 35000L)))));

        run(client -> assertThat(client.lookup("15", new BigDecimal("35000")))
                .isEqualTo(new BankTransferOutcome.Failed("tr-1", "ACCOUNT_HOLDER_MISMATCH")));
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "idempotencyKey 불일치 | tr-1 | 16 | COMPLETED | | 35000",
            "amount 불일치 | tr-1 | 15 | COMPLETED | | 1",
            "transferId 누락 | | 15 | COMPLETED | | 35000",
            "status 누락 | tr-1 | 15 | | | 35000",
            "failureCode 누락 | tr-1 | 15 | FAILED | | 35000",
            "알 수 없는 failureCode | tr-1 | 15 | FAILED | ACCOUNT_FROZEN | 35000"
    })
    @DisplayName("GET 200인데 누락, 불일치, 알 수 없는 failureCode면 ReviewRequired")
    void lookupReviewRequired(String name, String transferId, String key, String recordStatus, String failureCode,
                              Long amount) {
        bank.stubFor(get(TRANSFER_15).willReturn(okJson(envelope(200, null,
                record(transferId, key, recordStatus, failureCode, amount)))));

        run(client -> assertThat(client.lookup("15", new BigDecimal("35000")))
                .isInstanceOfSatisfying(BankTransferOutcome.ReviewRequired.class,
                        review -> assertThat(review.reason()).startsWith("GET 200")));
    }

    @Test
    @DisplayName("GET 404 TRANSFER_NOT_FOUND면 NotFound, 401이면 Unauthorized, 5xx와 그 밖은 Unknown")
    void lookupErrors() {
        stubGet(404, "TRANSFER_NOT_FOUND");
        run(client -> assertThat(client.lookup("15", new BigDecimal("35000")))
                .isInstanceOf(BankTransferOutcome.NotFound.class));

        stubGet(401, "UNAUTHORIZED");
        run(client -> assertThat(client.lookup("15", new BigDecimal("35000")))
                .isEqualTo(new BankTransferOutcome.Unauthorized("GET 401 UNAUTHORIZED")));

        stubGet(500, "INTERNAL_ERROR");
        run(client -> assertThat(client.lookup("15", new BigDecimal("35000")))
                .isEqualTo(new BankTransferOutcome.Unknown("GET 500 INTERNAL_ERROR")));

        stubGet(404, "NOT_FOUND");
        run(client -> assertThat(client.lookup("15", new BigDecimal("35000")))
                .isEqualTo(new BankTransferOutcome.Unknown("GET 404 NOT_FOUND")));
    }

    private static void stubPost(int status, String code, String data) {
        bank.stubFor(post(TRANSFERS).willReturn(aResponse().withStatus(status)
                .withHeader("Content-Type", "application/json")
                .withBody(envelope(status, code, data))));
    }

    private static void stubGet(int status, String code) {
        bank.stubFor(get(TRANSFER_15).willReturn(aResponse().withStatus(status)
                .withHeader("Content-Type", "application/json")
                .withBody(envelope(status, code, null))));
    }

    private static void run(Consumer<BankTransferClient> assertion) {
        new ApplicationContextRunner()
                .withConfiguration(autoConfigurations())
                .withUserConfiguration(BankClientConfig.class)
                .withPropertyValues(properties(bank.baseUrl()))
                .run(context -> assertion.accept(context.getBean(BankTransferClient.class)));
    }

    static AutoConfigurations autoConfigurations() {
        return AutoConfigurations.of(
                HttpClientAutoConfiguration.class,
                ImperativeHttpClientAutoConfiguration.class,
                HttpServiceClientPropertiesAutoConfiguration.class,
                RestClientAutoConfiguration.class,
                HttpServiceClientAutoConfiguration.class,
                InternalApiClientAutoConfiguration.class);
    }

    // application.yml의 bank 그룹 설정과 같은 값
    private static String[] properties(String baseUrl) {
        return new String[]{
                "custom.bank.mode=http",
                "custom.bank.base-url=" + baseUrl,
                "custom.bank.api-key=" + BANK_KEY,
                "spring.http.serviceclient.bank.base-url=${custom.bank.base-url}",
                "spring.http.serviceclient.bank.connect-timeout=3s",
                "spring.http.serviceclient.bank.read-timeout=5s",
                "internal-api.key=" + INTERNAL_KEY,
                "internal-api.groups=internal-member"};
    }
}
