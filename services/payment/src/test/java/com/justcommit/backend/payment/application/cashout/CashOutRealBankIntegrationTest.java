package com.justcommit.backend.payment.application.cashout;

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
import com.justcommit.backend.payment.domain.Wallet;
import com.justcommit.backend.payment.infrastructure.bank.BankApi;
import com.justcommit.backend.payment.infrastructure.bank.BankProperties;
import com.justcommit.backend.payment.infrastructure.bank.BankTransferClient;
import com.justcommit.backend.payment.infrastructure.bank.BankTransferOutcome;
import com.justcommit.backend.payment.infrastructure.bank.BankTransferRequest;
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
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.http.client.autoconfigure.HttpClientAutoConfiguration;
import org.springframework.boot.http.client.autoconfigure.imperative.ImperativeHttpClientAutoConfiguration;
import org.springframework.boot.http.client.autoconfigure.service.HttpServiceClientPropertiesAutoConfiguration;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.restclient.autoconfigure.RestClientAutoConfiguration;
import org.springframework.boot.restclient.autoconfigure.service.HttpServiceClientAutoConfiguration;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;






















// 실제 모의 은행 서버(https://github.com/ssem-i/bank)와 인출 신청, 결과 불명 복구를 끝까지 돌린다.
// 기본 빌드에서는 돌지 않는다. 은행을 FAULT_MODE=none, FAULT_DELAY_MS=10000, 새 DB_PATH로 띄우고 아래 환경변수를 줄 때만:
//   BANK_E2E_BASE_URL=http://127.0.0.1:3001 BANK_E2E_API_KEY=<은행의 BANK_API_KEY> ./gradlew :services:payment:test --tests '*RealBank*'
// 인출 건 ID가 은행 멱등 키라 은행 DB를 재사용하면 이전 실행과 키가 겹쳐 409가 날 수 있다. FAULT_MODE=error, slow는 은행을 다시 띄워야 해서 여기서 다루지 않는다
@DataJpaTest(properties = {
        "spring.jpa.hibernate.ddl-auto=validate",
        "custom.bank.mode=http",
        "custom.bank.base-url=${BANK_E2E_BASE_URL:}",
        "custom.bank.api-key=${BANK_E2E_API_KEY:}",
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
@EnabledIfEnvironmentVariable(named = "BANK_E2E_BASE_URL", matches = ".+")
class CashOutRealBankIntegrationTest {

    private static final Long MEMBER_ID = 42L;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        SharedPostgres.register(registry);
    }

    @Autowired CashOutFacade cashOutFacade;
    @Autowired CashOutService cashOutService;
    @Autowired CashOutRecoveryService cashOutRecoveryService;
    @Autowired CashOutRepository cashOutRepository;
    @Autowired WalletRepository walletRepository;
    @Autowired WalletTransactionRepository walletTransactionRepository;
    @Autowired BankTransferClient bankTransferClient;
    @Autowired BankApi bankApi;
    @Autowired BankProperties bankProperties;
    @Autowired JdbcTemplate jdbcTemplate;

    @MockitoBean MemberAccountClient memberAccountClient;

    @BeforeEach
    void setUp() {
        walletRepository.save(Wallet.forMember(MEMBER_ID));
        jdbcTemplate.update("update wallet set balance = 100000 where member_id = ?", MEMBER_ID);
    }

    @AfterEach
    void cleanUp() {
        cashOutRepository.deleteAllInBatch();
        walletTransactionRepository.deleteAllInBatch();
        jdbcTemplate.update("delete from wallet where wallet_type = 'MEMBER'");
        jdbcTemplate.update("update wallet set balance = 0 where wallet_type = 'REVENUE'");
    }

    @Test
    @DisplayName("실제 은행: 일반 계좌 → COMPLETED, 은행 조회도 COMPLETED")
    void completes() {
        CashOutResult result = request("11122233334444");

        assertThat(result.status()).isEqualTo(CashOutStatus.COMPLETED);
        assertThat(bankTransferClient.lookup(String.valueOf(result.cashOutId()), new BigDecimal("3000")))
                .isInstanceOf(BankTransferOutcome.Completed.class);
        assertThat(balance()).isEqualByComparingTo("97000");
    }

    @Test
    @DisplayName("실제 은행: 끝자리 0000, 8888 → FAILED, 잔액 복원, last_error는 failureCode")
    void definiteFailures() {
        CashOutResult invalid = request("11122233330000", "key-0000");
        CashOutResult mismatch = request("11122233338888", "key-8888");

        assertThat(invalid.status()).isEqualTo(CashOutStatus.FAILED);
        assertThat(mismatch.status()).isEqualTo(CashOutStatus.FAILED);
        assertThat(lastError(invalid.cashOutId())).isEqualTo("INVALID_ACCOUNT");
        assertThat(lastError(mismatch.cashOutId())).isEqualTo("ACCOUNT_HOLDER_MISMATCH");
        assertThat(balance()).isEqualByComparingTo("100000");
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from wallet_transaction where ref_type = 'CASH_OUT_RESTORE'", Integer.class))
                .isEqualTo(2);
    }

    @Test
    @DisplayName("실제 은행: 끝자리 9999(처리 후 응답 유실) → PENDING → 복구 GET으로 COMPLETED, 은행 기록은 처음 지급 1건")
    void lostResponseRecovered() {
        CashOutResult result = request("11122233339999");
        assertThat(result.status()).isEqualTo(CashOutStatus.PENDING);
        String transferId = transferId(result.cashOutId());

        recover(result.cashOutId());

        assertThat(status(result.cashOutId())).isEqualTo(CashOutStatus.COMPLETED);
        assertThat(transferId(result.cashOutId())).isEqualTo(transferId);
        assertThat(balance()).isEqualByComparingTo("97000");
    }

    @Test
    @DisplayName("실제 은행: 은행이 받은 적 없는 PENDING → GET 404 → 신청 시점 스냅샷으로 재지급 → COMPLETED. 같은 스냅샷을 다시 보내도 409가 아니다")
    void retransferWithSnapshot() {
        MemberAccount account = account("11122233335555");
        // 처리 전 실패(FAULT_MODE=error, slow)처럼 은행에 기록 없이 PENDING만 남은 건
        Long cashOutId = cashOutService.request(MEMBER_ID, "key-snapshot", new BigDecimal("3000"), account)
                .result().cashOutId();
        assertThat(bankTransferClient.lookup(String.valueOf(cashOutId), new BigDecimal("3000")))
                .isInstanceOf(BankTransferOutcome.NotFound.class);

        recover(cashOutId);

        assertThat(status(cashOutId)).isEqualTo(CashOutStatus.COMPLETED);
        BankTransferOutcome again = bankTransferClient.transfer(new BankTransferRequest(String.valueOf(cashOutId),
                account.bankCode(), account.accountNo(), account.accountHolder(), new BigDecimal("3000")));
        assertThat(again).isEqualTo(new BankTransferOutcome.Completed(transferId(cashOutId)));
    }

    @Test
    @DisplayName("실제 은행: 같은 키에 다른 본문이면 409 → ReviewRequired")
    void reusedKeyNeedsReview() {
        CashOutResult result = request("11122233334444");
        assertThat(result.status()).isEqualTo(CashOutStatus.COMPLETED);

        BankTransferOutcome outcome = bankTransferClient.transfer(new BankTransferRequest(
                String.valueOf(result.cashOutId()), "004", "11122233334444", "홍길동", new BigDecimal("3001")));

        assertThat(outcome).isEqualTo(new BankTransferOutcome.ReviewRequired("POST 409 IDEMPOTENCY_KEY_REUSED"));
    }

    @Test
    @DisplayName("실제 은행: API 키가 틀리면 POST, GET 모두 401 → Unauthorized")
    void wrongApiKey() {
        BankTransferClient wrongKey = new com.justcommit.backend.payment.infrastructure.bank.RestBankTransferClient(
                bankApi, new BankProperties(bankProperties.baseUrl(), "wrong-key"));

        assertThat(wrongKey.transfer(new BankTransferRequest("999999999", "004", "11122233334444", "홍길동",
                new BigDecimal("3000"))))
                .isEqualTo(new BankTransferOutcome.Unauthorized("POST 401 UNAUTHORIZED"));
        assertThat(wrongKey.lookup("999999999", new BigDecimal("3000")))
                .isEqualTo(new BankTransferOutcome.Unauthorized("GET 401 UNAUTHORIZED"));
    }

    private CashOutResult request(String accountNo) {
        return request(accountNo, "key-" + accountNo);
    }

    private CashOutResult request(String accountNo, String key) {
        given(memberAccountClient.getAccount(MEMBER_ID)).willReturn(account(accountNo));
        return cashOutFacade.requestCashOut(MEMBER_ID, key, new BigDecimal("3000"));
    }

    private static MemberAccount account(String accountNo) {
        return new MemberAccount("004", accountNo, "홍길동");
    }

    private void recover(Long cashOutId) {
        jdbcTemplate.update("update cash_out set next_attempt_at = ? where id = ?",
                java.time.LocalDateTime.now().minusSeconds(1), cashOutId);
        assertThat(cashOutRecoveryService.recoverDue()).isEqualTo(1);
    }

    private String transferId(Long cashOutId) {
        return bankApi.getTransfer(bankProperties.apiKey(), String.valueOf(cashOutId)).data().transferId();
    }

    private CashOutStatus status(Long cashOutId) {
        return cashOutRepository.findById(cashOutId).orElseThrow().getStatus();
    }

    private String lastError(Long cashOutId) {
        return cashOutRepository.findById(cashOutId).orElseThrow().getLastError();
    }

    private BigDecimal balance() {
        return walletRepository.findByMemberId(MEMBER_ID).orElseThrow().getBalance();
    }
}
