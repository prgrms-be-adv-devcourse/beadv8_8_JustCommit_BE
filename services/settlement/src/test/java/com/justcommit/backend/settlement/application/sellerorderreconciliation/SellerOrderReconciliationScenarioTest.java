package com.justcommit.backend.settlement.application.sellerorderreconciliation;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.extension.ResponseDefinitionTransformerV2;
import com.github.tomakehurst.wiremock.http.QueryParameter;
import com.github.tomakehurst.wiremock.http.Request;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.justcommit.backend.common.testcontainers.SharedPostgres;
import com.justcommit.backend.settlement.application.SettlementService;
import com.justcommit.backend.settlement.domain.reconciliation.ReconciliationRunResult;
import com.justcommit.backend.settlement.infrastructure.repository.SettlementRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

// 판매자 주문 대사 시나리오: market 자리에 WireMock을 두고 실제 HTTP 클라이언트(internal-market 그룹), 실제 PostgreSQL로
// 대사 한 회차를 돌려 불일치 기록과 실행 결과를 확인한다.
// WireMock 응답은 FakeMarket이 market API처럼 confirmedAt [from, to)로 거르고 (confirmedAt, sellerOrderId) 순서 커서로 나눈다.
// 정산은 이벤트 리스너와 같은 SettlementService로 만들어 판매자 주문 종료 시각 저장까지 함께 본다.
// 대사 스케줄러 빈은 켜되 cron을 "-"로 꺼서 테스트가 직접 부를 때만 돈다
@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
class SellerOrderReconciliationScenarioTest {

    private static final String TARGETS = "/internal/v1/sellerOrders/settlementTargets";
    private static final long SELLER_ID = 7L;
    private static final Duration LOOKBACK = Duration.ofDays(2);
    private static final Duration GRACE = Duration.ofMinutes(30);

    static final FakeMarket FAKE_MARKET = new FakeMarket();

    @RegisterExtension
    static WireMockExtension market = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().extensions(FAKE_MARKET))
            .build();

    @DynamicPropertySource
    static void testProperties(DynamicPropertyRegistry registry) {
        SharedPostgres.register(registry);
        registry.add("jwt.public-key", SellerOrderReconciliationScenarioTest::newPublicKey);
        registry.add("internal-api.key", () -> "test-internal-key");
        registry.add("spring.kafka.listener.auto-startup", () -> "false");
        registry.add("custom.settlement.payout.enabled", () -> "false");
        registry.add("custom.settlement.reconciliation.enabled", () -> "false");
        registry.add("custom.settlement.seller-order-reconciliation.enabled", () -> "true");
        registry.add("custom.settlement.seller-order-reconciliation.cron", () -> "-");
        registry.add("outbox.scheduler.enabled", () -> "false");
        registry.add("spring.http.serviceclient.internal-market.base-url", market::baseUrl);
    }

    @Autowired SellerOrderReconciliationService reconciliationService;
    @Autowired SellerOrderReconciliationScheduler reconciliationScheduler;
    @Autowired SettlementService settlementService;
    @Autowired SettlementRepository settlementRepository;
    @Autowired JdbcTemplate jdbcTemplate;

    private final LocalDateTime now = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
    private long sellerOrderSeq = 0;

    @BeforeEach
    void cleanUp() {
        settlementRepository.deleteAll();
        jdbcTemplate.execute(
                "truncate table seller_order_reconciliation_mismatch, seller_order_reconciliation_run, shedlock");
        FAKE_MARKET.items.clear();
        market.resetAll();
        market.stubFor(get(urlPathEqualTo(TARGETS)).atPriority(5)
                .willReturn(aResponse().withTransformers(FakeMarket.NAME)));
    }

    @Test
    @DisplayName("정상: 구매 확정, 일부 반품, 전부 반품이 market과 같으면 불일치가 없고 종료 시각이 정산에 저장된다")
    void normalSellerOrdersHaveNoMismatch() {
        LocalDateTime closedAt = now.minusHours(3);
        long confirmed = purchaseConfirmed(closedAt, "30000", "3000", "0");
        long partiallyReturned = purchaseConfirmed(closedAt, "30000", "3000", "6000");
        long returned = returned(closedAt, "9000");

        assertThat(reconciliationService.reconcile()).isEqualTo(ReconciliationRunResult.SUCCEEDED);

        assertThat(mismatches()).isEmpty();
        assertThat(lastRun()).containsEntry("result", "SUCCEEDED").containsEntry("target_count", 3)
                .containsEntry("mismatch_count", 0).containsEntry("failed_page_count", 0);
        assertThat(closedAtOf(confirmed)).isEqualTo(closedAt);
        assertThat(closedAtOf(partiallyReturned)).isEqualTo(closedAt);
        assertThat(closedAtOf(returned)).isEqualTo(closedAt);
    }

    @Test
    @DisplayName("market 종료 기록은 있는데 정산이 없으면 MISSING_SETTLEMENT, 유예 30분 안에 끝난 주문은 기록하지 않는다")
    void missingSettlement() {
        long missing = marketOnly(now.minusHours(1), "PURCHASE_CONFIRMED", "30000", "3000", "0");
        marketOnly(now.minusMinutes(10), "PURCHASE_CONFIRMED", "30000", "3000", "0");

        reconciliationService.reconcile();

        assertThat(mismatches()).containsExactly(missing + " MISSING_SETTLEMENT");
        assertThat(lastRun()).containsEntry("target_count", 1);
    }

    @Test
    @DisplayName("종류, 판매액, 배송비, 판매자 부담금이 다르면 SETTLEMENT_MISMATCH")
    void settlementMismatch() {
        LocalDateTime closedAt = now.minusHours(2);
        long wrongSale = settledButMarketSays(closedAt, "PURCHASE_CONFIRMED", "29000", "3000", "0");
        long wrongShipping = settledButMarketSays(closedAt, "PURCHASE_CONFIRMED", "30000", "4000", "0");
        long wrongBurden = settledButMarketSays(closedAt, "PURCHASE_CONFIRMED", "30000", "3000", "6000");
        long wrongType = settledButMarketSays(closedAt, "RETURNED", "0", "0", "3000");

        reconciliationService.reconcile();

        assertThat(mismatches()).containsExactlyInAnyOrder(
                wrongSale + " SETTLEMENT_MISMATCH",
                wrongShipping + " SETTLEMENT_MISMATCH",
                wrongBurden + " SETTLEMENT_MISMATCH",
                wrongType + " SETTLEMENT_MISMATCH");
        assertThat(jdbcTemplate.queryForMap(
                "select expected, actual from seller_order_reconciliation_mismatch where seller_order_id = ?",
                wrongSale))
                .containsEntry("expected", "PURCHASE_CONFIRMED 판매액 29000, 배송비 3000, 판매자 부담금 0, 종료 시각 "
                        + closedAt)
                .hasEntrySatisfying("actual", actual -> assertThat((String) actual)
                        .startsWith("PURCHASE_CONFIRMED 판매액 30000, 배송비 3000, 판매자 부담금 0"));
    }

    @Test
    @DisplayName("종료 시각이 기간 안인 정산인데 market에 없으면 ORPHAN_SETTLEMENT, 유예 30분 안이면 기록하지 않는다")
    void orphanSettlement() {
        long orphan = settlementOnly(now.minusHours(5));
        settlementOnly(now.minusMinutes(10));

        reconciliationService.reconcile();

        assertThat(mismatches()).containsExactly(orphan + " ORPHAN_SETTLEMENT");
    }

    @Test
    @DisplayName("기간 경계: 기간 시작 직전에 끝나고 시작 뒤에 정산이 생긴 판매자 주문은 양쪽 모두 기간 밖이라 불일치가 없다")
    void windowBoundary() {
        // market은 confirmedAt으로 거르고, 고아 판단도 생성 시각(지금)이 아니라 같은 종료 시각으로 거른다
        purchaseConfirmed(now.minus(LOOKBACK).minusMinutes(1), "30000", "3000", "0");

        assertThat(reconciliationService.reconcile()).isEqualTo(ReconciliationRunResult.SUCCEEDED);

        assertThat(mismatches()).isEmpty();
        assertThat(lastRun()).containsEntry("target_count", 0);
    }

    @Test
    @DisplayName("종료 시각이 null인 기존 정산은 고아 판단에서 빠지지만, market에 있으면 기간과 상관없이 값을 비교한다")
    void legacySettlementWithoutClosedAt() {
        settlementService.settle(++sellerOrderSeq, SELLER_ID, new BigDecimal("30000"), new BigDecimal("3000"),
                BigDecimal.ZERO, "몬스테라", null);
        long sameValues = ++sellerOrderSeq;
        settlementService.settle(sameValues, SELLER_ID, new BigDecimal("30000"), new BigDecimal("3000"),
                BigDecimal.ZERO, "몬스테라", null);
        FAKE_MARKET.add(sameValues, "PURCHASE_CONFIRMED", "30000", "3000", "0", now.minusHours(1));
        long differentValues = ++sellerOrderSeq;
        settlementService.settle(differentValues, SELLER_ID, new BigDecimal("30000"), new BigDecimal("3000"),
                BigDecimal.ZERO, "몬스테라", null);
        FAKE_MARKET.add(differentValues, "PURCHASE_CONFIRMED", "30000", "3000", "6000", now.minusHours(1));

        reconciliationService.reconcile();

        assertThat(mismatches()).containsExactly(differentValues + " SETTLEMENT_MISMATCH");
    }

    @ParameterizedTest(name = "실패한 페이지: {0}")
    @ValueSource(strings = {"첫 페이지 500", "두 번째 페이지 500", "data 없는 응답"})
    @DisplayName("market 조회가 한 페이지라도 실패하면 이번 회차는 불일치를 하나도 기록하지 않고 FAILED")
    void marketFailureRecordsNothing(String failure) {
        for (int i = 0; i < 150; i++) {
            marketOnly(now.minusHours(1).plusSeconds(i), "PURCHASE_CONFIRMED", "30000", "3000", "0");
        }
        settlementOnly(now.minusHours(2)); // 비교했다면 ORPHAN_SETTLEMENT
        switch (failure) {
            case "첫 페이지 500" -> market.stubFor(get(urlPathEqualTo(TARGETS)).atPriority(1)
                    .willReturn(aResponse().withStatus(500)));
            case "두 번째 페이지 500" -> market.stubFor(get(urlPathEqualTo(TARGETS)).atPriority(1)
                    .withQueryParam("cursor", matching(".+"))
                    .willReturn(aResponse().withStatus(500)));
            default -> market.stubFor(get(urlPathEqualTo(TARGETS)).atPriority(1)
                    .willReturn(okJson("{\"status\":200,\"message\":\"정산 대상 판매자 주문을 조회했습니다.\"}")));
        }

        assertThat(reconciliationService.reconcile()).isEqualTo(ReconciliationRunResult.FAILED);

        assertThat(mismatches()).isEmpty();
        assertThat(lastRun()).containsEntry("result", "FAILED").containsEntry("mismatch_count", 0)
                .containsEntry("failed_page_count", 1);
    }

    @ParameterizedTest(name = "market 응답: {0}")
    @ValueSource(strings = {"같은 nextCursor 반복", "같은 페이지 sellerOrderId 중복", "다른 페이지 sellerOrderId 중복"})
    @DisplayName("market 응답의 커서가 어긋나면(같은 nextCursor 반복, sellerOrderId 중복) 이번 회차는 불일치를 기록하지 않고 FAILED")
    void inconsistentMarketPagesRecordNothing(String failure) {
        LocalDateTime closedAt = now.minusHours(1);
        long first = ++sellerOrderSeq;
        long second = ++sellerOrderSeq;
        settlementOnly(now.minusHours(2)); // 비교했다면 ORPHAN_SETTLEMENT
        String cursor = closedAt + "_" + first;
        switch (failure) {
            case "같은 nextCursor 반복" -> {
                // 두 번째 페이지가 다시 같은 cursor를 주면 끝나지 않으므로 응답 오류로 본다
                stubPage(null, List.of(item(first, closedAt)), cursor);
                stubPage(cursor, List.of(item(second, closedAt)), cursor);
            }
            case "같은 페이지 sellerOrderId 중복" ->
                    stubPage(null, List.of(item(first, closedAt), item(first, closedAt)), null);
            default -> {
                stubPage(null, List.of(item(first, closedAt)), cursor);
                stubPage(cursor, List.of(item(first, closedAt)), null);
            }
        }

        assertThat(reconciliationService.reconcile()).isEqualTo(ReconciliationRunResult.FAILED);

        // first, second는 정산이 없어 비교했다면 MISSING_SETTLEMENT가 나왔을 것
        assertThat(mismatches()).isEmpty();
        assertThat(lastRun()).containsEntry("result", "FAILED").containsEntry("mismatch_count", 0)
                .containsEntry("failed_page_count", 1);
    }

    @ParameterizedTest(name = "null인 칸: {0}")
    @ValueSource(strings = {"type", "saleAmount", "shippingFee", "sellerBurdenAmount", "confirmedAt"})
    @DisplayName("market 응답에 type, 금액, confirmedAt 중 하나라도 없으면 응답 오류라 불일치로 기록하지 않고 FAILED")
    void missingFieldRecordsNothing(String field) {
        LocalDateTime closedAt = now.minusHours(1);
        // 정산과 값이 같은 판매자 주문: 빠진 칸을 불일치로 비교했다면 SETTLEMENT_MISMATCH가 나왔을 것
        long sellerOrderId = ++sellerOrderSeq;
        settlementService.settle(sellerOrderId, SELLER_ID, new BigDecimal("30000"), new BigDecimal("3000"),
                BigDecimal.ZERO, "몬스테라", closedAt);
        String item = """
                {"sellerOrderId":%d,"sellerId":%d,"type":"PURCHASE_CONFIRMED","saleAmount":30000,"shippingFee":3000,\
                "sellerBurdenAmount":0,"confirmedAt":"%s"}""".formatted(sellerOrderId, SELLER_ID, closedAt)
                .replaceFirst("\"" + field + "\":(\"[^\"]*\"|[0-9]+)", "\"" + field + "\":null");
        market.stubFor(get(urlPathEqualTo(TARGETS)).atPriority(1).willReturn(okJson("""
                {"status":200,"message":"정산 대상 판매자 주문을 조회했습니다.","data":{"items":[%s],"nextCursor":null}}
                """.formatted(item))));

        assertThat(reconciliationService.reconcile()).isEqualTo(ReconciliationRunResult.FAILED);

        assertThat(mismatches()).isEmpty();
        assertThat(lastRun()).containsEntry("result", "FAILED").containsEntry("mismatch_count", 0)
                .containsEntry("failed_page_count", 1);
    }

    @Test
    @DisplayName("고아 후보 조회는 market과 같은 [from, to): from과 to - 1µs는 포함, from - 1µs와 to는 제외")
    void orphanCandidateWindowBoundary() {
        LocalDateTime from = now.minusHours(10);
        LocalDateTime to = now.minusHours(5);
        settlementOnly(from.minus(1, ChronoUnit.MICROS));
        long atFrom = settlementOnly(from);
        long justBeforeTo = settlementOnly(to.minus(1, ChronoUnit.MICROS));
        settlementOnly(to);

        assertThat(settlementRepository.findSellerOrderSettlementsClosedBetween(from, to))
                .extracting(SellerOrderSettlement::sellerOrderId)
                .containsExactly(atFrom, justBeforeTo);
    }

    @Test
    @DisplayName("같은 불일치를 두 회차가 찾아도 미해결 행은 한 건이다")
    void sameMismatchRecordedOnce() {
        long missing = marketOnly(now.minusHours(1), "PURCHASE_CONFIRMED", "30000", "3000", "0");

        reconciliationService.reconcile();
        reconciliationService.reconcile();

        assertThat(mismatches()).containsExactly(missing + " MISSING_SETTLEMENT");
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from seller_order_reconciliation_run where result = 'SUCCEEDED'", Integer.class))
                .isEqualTo(2);
    }

    @Test
    @DisplayName("market을 커서로 끝까지 읽는다: 150건이면 100개씩 2번 부르고, 기간은 [지금 - 2일, 지금 - 30분)")
    void readsAllPagesWithWindow() {
        LocalDateTime sameTime = now.minusHours(1);
        for (int i = 0; i < 150; i++) {
            // 같은 시각의 판매자 주문이 페이지 경계를 넘어도 빠지거나 겹치지 않아야 한다
            purchaseConfirmed(i < 120 ? sameTime : sameTime.plusSeconds(i), "30000", "3000", "0");
        }

        assertThat(reconciliationService.reconcile()).isEqualTo(ReconciliationRunResult.SUCCEEDED);

        market.verify(2, getRequestedFor(urlPathEqualTo(TARGETS)));
        assertThat(mismatches()).isEmpty();
        assertThat(lastRun()).containsEntry("target_count", 150);
        Request first = market.getAllServeEvents().getLast().getRequest();
        LocalDateTime from = LocalDateTime.parse(first.queryParameter("from").firstValue());
        LocalDateTime to = LocalDateTime.parse(first.queryParameter("to").firstValue());
        assertThat(first.queryParameter("size").firstValue()).isEqualTo("100");
        assertThat(first.queryParameter("cursor").isPresent()).isFalse();
        assertThat(Duration.between(from, to)).isEqualTo(LOOKBACK.minus(GRACE));
        assertThat(to).isCloseTo(now.minus(GRACE), within(1, ChronoUnit.MINUTES));
    }

    @Test
    @DisplayName("사이 회차가 실패해 마지막 성공 회차의 조회 상한이 2일보다 앞이면 거기부터 이어서 본다 (유예로 미룬 구간이 빠지지 않음)")
    void continuesFromLastSucceededWindow() {
        // 월요일 성공(상한 = 월 09:50 - 30분), 화요일 실패 뒤 수요일 회차를 흉내 낸다
        LocalDateTime lastTo = now.minus(LOOKBACK).minusHours(1);
        insertSucceededRun(lastTo.minus(LOOKBACK), lastTo);
        long deferred = marketOnly(lastTo.plusMinutes(10), "PURCHASE_CONFIRMED", "30000", "3000", "0");
        marketOnly(lastTo.minusMinutes(10), "PURCHASE_CONFIRMED", "30000", "3000", "0"); // 지난 회차가 이미 봄

        assertThat(reconciliationService.reconcile()).isEqualTo(ReconciliationRunResult.SUCCEEDED);

        assertThat(mismatches()).containsExactly(deferred + " MISSING_SETTLEMENT");
        assertThat(firstRequestFrom()).isEqualTo(lastTo);
        assertThat(lastRun()).containsEntry("window_from", Timestamp.valueOf(lastTo));
    }

    @Test
    @DisplayName("마지막 성공 회차의 조회 상한이 2일 안이면 평소대로 [지금 - 2일, 지금 - 30분)을 보고 그 기간을 실행 이력에 남긴다")
    void usesLookbackWhenLastSucceededIsRecent() {
        insertSucceededRun(now.minus(LOOKBACK).minusDays(1), now.minusDays(1));
        marketOnly(now.minus(LOOKBACK).minusMinutes(10), "PURCHASE_CONFIRMED", "30000", "3000", "0");

        reconciliationService.reconcile();

        assertThat(mismatches()).isEmpty();
        LocalDateTime from = firstRequestFrom();
        assertThat(from).isCloseTo(now.minus(LOOKBACK), within(1, ChronoUnit.MINUTES));
        Map<String, Object> run = lastRun();
        assertThat(((Timestamp) run.get("window_from")).toLocalDateTime()).isEqualTo(from);
        assertThat(Duration.between(((Timestamp) run.get("window_from")).toLocalDateTime(),
                ((Timestamp) run.get("window_to")).toLocalDateTime())).isEqualTo(LOOKBACK.minus(GRACE));
    }

    // 같은 JVM의 두 스레드로 두 인스턴스를 흉내 낸다. 잠금은 DB(shedlock 행)에 잡히므로 인스턴스가 달라도 같다
    @Test
    @DisplayName("두 인스턴스가 동시에 대사를 시작해도 ShedLock으로 한 번만 돈다")
    void runsOnceWithShedLock() throws Exception {
        purchaseConfirmed(now.minusHours(1), "30000", "3000", "0");
        market.stubFor(get(urlPathEqualTo(TARGETS)).atPriority(1)
                .willReturn(aResponse().withTransformers(FakeMarket.NAME).withFixedDelay(500)));

        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(executor.submit(() -> {
                    start.await();
                    reconciliationScheduler.reconcile();
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }

        market.verify(1, getRequestedFor(urlPathEqualTo(TARGETS)));
        assertThat(jdbcTemplate.queryForObject("select count(*) from seller_order_reconciliation_run", Integer.class))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("select count(*) from shedlock where name = 'sellerOrderReconcile'",
                Integer.class)).isEqualTo(1);
    }

    // ---- 데이터 준비

    // market과 정산이 같은 값인 구매 확정 판매자 주문
    private long purchaseConfirmed(LocalDateTime closedAt, String saleAmount, String shippingFee,
                                   String sellerBurdenAmount) {
        long sellerOrderId = ++sellerOrderSeq;
        settlementService.settle(sellerOrderId, SELLER_ID, new BigDecimal(saleAmount), new BigDecimal(shippingFee),
                new BigDecimal(sellerBurdenAmount), "몬스테라", closedAt);
        FAKE_MARKET.add(sellerOrderId, "PURCHASE_CONFIRMED", saleAmount, shippingFee, sellerBurdenAmount, closedAt);
        return sellerOrderId;
    }

    // market과 정산이 같은 값인 전부 반품 판매자 주문
    private long returned(LocalDateTime closedAt, String sellerBurdenAmount) {
        long sellerOrderId = ++sellerOrderSeq;
        settlementService.settleReturned(sellerOrderId, SELLER_ID, new BigDecimal(sellerBurdenAmount), "몬스테라",
                closedAt);
        FAKE_MARKET.add(sellerOrderId, "RETURNED", "0", "0", sellerBurdenAmount, closedAt);
        return sellerOrderId;
    }

    // 정산은 판매액 30000, 배송비 3000, 부담금 0인 구매 확정이고 market은 주어진 값
    private long settledButMarketSays(LocalDateTime closedAt, String type, String saleAmount, String shippingFee,
                                      String sellerBurdenAmount) {
        long sellerOrderId = ++sellerOrderSeq;
        settlementService.settle(sellerOrderId, SELLER_ID, new BigDecimal("30000"), new BigDecimal("3000"),
                BigDecimal.ZERO, "몬스테라", closedAt);
        FAKE_MARKET.add(sellerOrderId, type, saleAmount, shippingFee, sellerBurdenAmount, closedAt);
        return sellerOrderId;
    }

    private long marketOnly(LocalDateTime closedAt, String type, String saleAmount, String shippingFee,
                            String sellerBurdenAmount) {
        long sellerOrderId = ++sellerOrderSeq;
        FAKE_MARKET.add(sellerOrderId, type, saleAmount, shippingFee, sellerBurdenAmount, closedAt);
        return sellerOrderId;
    }

    private long settlementOnly(LocalDateTime closedAt) {
        long sellerOrderId = ++sellerOrderSeq;
        settlementService.settle(sellerOrderId, SELLER_ID, new BigDecimal("30000"), new BigDecimal("3000"),
                BigDecimal.ZERO, "몬스테라", closedAt);
        return sellerOrderId;
    }

    // ---- market 응답 직접 지정 (FakeMarket보다 우선)

    // cursor가 null이면 첫 페이지(cursor 없음) 요청에, 아니면 그 cursor 요청에 답한다
    private void stubPage(String cursor, List<FakeMarket.Item> items, String nextCursor) {
        String body = """
                {"status":200,"message":"정산 대상 판매자 주문을 조회했습니다.","data":{"items":[%s],"nextCursor":%s}}
                """.formatted(items.stream().map(FakeMarket.Item::json).collect(Collectors.joining(",")),
                nextCursor == null ? "null" : "\"" + nextCursor + "\"");
        market.stubFor(get(urlPathEqualTo(TARGETS)).atPriority(1)
                .withQueryParam("cursor", cursor == null ? absent() : equalTo(cursor))
                .willReturn(okJson(body)));
    }

    private static FakeMarket.Item item(long sellerOrderId, LocalDateTime confirmedAt) {
        return new FakeMarket.Item(sellerOrderId, "PURCHASE_CONFIRMED", "30000", "3000", "0", confirmedAt);
    }

    private void insertSucceededRun(LocalDateTime windowFrom, LocalDateTime windowTo) {
        jdbcTemplate.update("""
                insert into seller_order_reconciliation_run
                       (started_at, finished_at, result, window_from, window_to,
                        target_count, mismatch_count, failed_page_count)
                values (?, ?, 'SUCCEEDED', ?, ?, 0, 0, 0)
                """, Timestamp.valueOf(windowTo), Timestamp.valueOf(windowTo), Timestamp.valueOf(windowFrom),
                Timestamp.valueOf(windowTo));
    }

    // ---- 결과 확인

    private List<String> mismatches() {
        return jdbcTemplate.queryForList(
                "select seller_order_id || ' ' || mismatch_type from seller_order_reconciliation_mismatch order by id",
                String.class);
    }

    // 이번 회차의 첫 market 요청(cursor 없음)에 보낸 from
    private LocalDateTime firstRequestFrom() {
        Request first = market.getAllServeEvents().getLast().getRequest();
        return LocalDateTime.parse(first.queryParameter("from").firstValue());
    }

    private Map<String, Object> lastRun() {
        return jdbcTemplate.queryForMap("select * from seller_order_reconciliation_run order by id desc limit 1");
    }

    private LocalDateTime closedAtOf(long sellerOrderId) {
        return settlementRepository.findBySellerOrderId(sellerOrderId).orElseThrow().getSellerOrderClosedAt();
    }

    private static String newPublicKey() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return Base64.getEncoder().encodeToString(generator.generateKeyPair().getPublic().getEncoded());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // market 정산 대상 조회 API를 흉내 낸다: confirmedAt [from, to), (confirmedAt, sellerOrderId) 오름차순,
    // cursor = 앞 페이지 마지막 행 "{confirmedAt}_{sellerOrderId}", size개씩
    static final class FakeMarket implements ResponseDefinitionTransformerV2 {

        static final String NAME = "fake-market";

        final List<Item> items = new CopyOnWriteArrayList<>();

        void add(long sellerOrderId, String type, String saleAmount, String shippingFee, String sellerBurdenAmount,
                 LocalDateTime confirmedAt) {
            items.add(new Item(sellerOrderId, type, saleAmount, shippingFee, sellerBurdenAmount, confirmedAt));
        }

        @Override
        public ResponseDefinition transform(ServeEvent serveEvent) {
            Request request = serveEvent.getRequest();
            LocalDateTime from = LocalDateTime.parse(request.queryParameter("from").firstValue());
            LocalDateTime to = LocalDateTime.parse(request.queryParameter("to").firstValue());
            int size = Integer.parseInt(request.queryParameter("size").firstValue());
            QueryParameter cursorParam = request.queryParameter("cursor");
            Item after = cursorParam.isPresent() ? Item.parseCursor(cursorParam.firstValue()) : null;

            List<Item> matched = items.stream()
                    .filter(item -> !item.confirmedAt.isBefore(from) && item.confirmedAt.isBefore(to))
                    .sorted(Item.ORDER)
                    .filter(item -> after == null || Item.ORDER.compare(item, after) > 0)
                    .toList();
            List<Item> page = matched.subList(0, Math.min(size, matched.size()));
            String nextCursor = matched.size() > size ? "\"" + page.getLast().cursor() + "\"" : "null";
            String body = """
                    {"status":200,"message":"정산 대상 판매자 주문을 조회했습니다.","data":{"items":[%s],"nextCursor":%s}}
                    """.formatted(page.stream().map(Item::json).collect(Collectors.joining(",")), nextCursor);
            return new ResponseDefinitionBuilder()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(body)
                    .build();
        }

        @Override
        public boolean applyGlobally() {
            return false;
        }

        @Override
        public String getName() {
            return NAME;
        }

        record Item(long sellerOrderId, String type, String saleAmount, String shippingFee,
                    String sellerBurdenAmount, LocalDateTime confirmedAt) {

            static final Comparator<Item> ORDER = Comparator.comparing(Item::confirmedAt)
                    .thenComparingLong(Item::sellerOrderId);

            String cursor() {
                return confirmedAt + "_" + sellerOrderId;
            }

            static Item parseCursor(String cursor) {
                int at = cursor.lastIndexOf('_');
                return new Item(Long.parseLong(cursor.substring(at + 1)), null, null, null, null,
                        LocalDateTime.parse(cursor.substring(0, at)));
            }

            String json() {
                return """
                        {"sellerOrderId":%d,"sellerId":%d,"type":"%s","saleAmount":%s,"shippingFee":%s,\
                        "sellerBurdenAmount":%s,"confirmedAt":"%s"}"""
                        .formatted(sellerOrderId, SELLER_ID, type, saleAmount, shippingFee, sellerBurdenAmount,
                                confirmedAt);
            }
        }
    }
}
