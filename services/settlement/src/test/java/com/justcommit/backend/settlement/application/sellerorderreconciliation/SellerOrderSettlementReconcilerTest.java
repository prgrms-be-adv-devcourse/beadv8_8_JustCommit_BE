package com.justcommit.backend.settlement.application.sellerorderreconciliation;

import com.justcommit.backend.settlement.client.market.SettlementTarget;
import com.justcommit.backend.settlement.domain.reconciliation.SellerOrderMismatchType;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SellerOrderSettlementReconcilerTest {

    private static final LocalDateTime CLOSED_AT = LocalDateTime.of(2026, 11, 29, 14, 0, 0, 123_456_000);

    @Test
    @DisplayName("구매 확정, 일부 반품, 전부 반품이 market과 같으면 불일치가 없다 (금액 scale 차이는 같은 값)")
    void sameValuesHaveNoMismatch() {
        List<SettlementTarget> targets = List.of(
                target(1L, "PURCHASE_CONFIRMED", "30000", "3000", "0"),
                target(2L, "PURCHASE_CONFIRMED", "30000", "3000", "6000"),
                target(3L, "RETURNED", "0", "0", "9000"));
        Map<Long, SellerOrderSettlement> settlements = Map.of(
                1L, settlement(1L, "30000.00", "3000", "0", CLOSED_AT),
                2L, settlement(2L, "30000", "3000", "6000", CLOSED_AT),
                3L, settlement(3L, "0", "0", "9000", CLOSED_AT));

        assertThat(SellerOrderSettlementReconciler.reconcile(targets, settlements, settlements.values())).isEmpty();
    }

    @Test
    @DisplayName("market에 있는데 정산이 없으면 MISSING_SETTLEMENT (expected는 market 값)")
    void missingSettlement() {
        List<DetectedSellerOrderMismatch> found = SellerOrderSettlementReconciler.reconcile(
                List.of(target(1L, "PURCHASE_CONFIRMED", "30000", "3000", "0")), Map.of(), List.of());

        assertThat(found).singleElement().satisfies(mismatch -> {
            assertThat(mismatch.sellerOrderId()).isEqualTo(1L);
            assertThat(mismatch.type()).isEqualTo(SellerOrderMismatchType.MISSING_SETTLEMENT);
            assertThat(mismatch.expected())
                    .isEqualTo("PURCHASE_CONFIRMED 판매액 30000, 배송비 3000, 판매자 부담금 0, 종료 시각 " + CLOSED_AT);
            assertThat(mismatch.actual()).isEqualTo("정산 없음");
        });
    }

    @ParameterizedTest(name = "market {0} {1}/{2}/{3} vs 정산 {4}/{5}/{6}")
    @CsvSource(nullValues = "null", value = {
            "PURCHASE_CONFIRMED, 30000, 3000, 0,    29000, 3000, 0",    // 판매액
            "PURCHASE_CONFIRMED, 30000, 3000, 0,    30000, 0,    0",    // 배송비
            "PURCHASE_CONFIRMED, 30000, 3000, 6000, 30000, 3000, 0",    // 판매자 부담금
            "PURCHASE_CONFIRMED, 30000, 3000, 0,    30000, null, 0",    // 옛 토픽 정산의 배송비 null
            "RETURNED,           0,     0,    9000, 30000, 3000, 9000", // 종류 (정산은 구매 확정)
            "PURCHASE_CONFIRMED, 30000, 3000, 0,    0,     0,    0",    // 종류 (정산은 전부 반품)
            "UNKNOWN,            0,     0,    9000, 0,     0,    9000"  // market이 모르는 종류를 보냄
    })
    @DisplayName("종류, 판매액, 배송비, 판매자 부담금 중 하나라도 다르면 판매자 주문당 SETTLEMENT_MISMATCH 한 건")
    void settlementMismatch(String type, String saleAmount, String shippingFee, String sellerBurdenAmount,
                            String settledSale, String settledShipping, String settledBurden) {
        SellerOrderSettlement settlement = settlement(1L, settledSale, settledShipping, settledBurden, null);

        List<DetectedSellerOrderMismatch> found = SellerOrderSettlementReconciler.reconcile(
                List.of(target(1L, type, saleAmount, shippingFee, sellerBurdenAmount)), Map.of(1L, settlement),
                List.of());

        assertThat(found).singleElement().satisfies(mismatch ->
                assertThat(mismatch.type()).isEqualTo(SellerOrderMismatchType.SETTLEMENT_MISMATCH));
    }

    @Test
    @DisplayName("SETTLEMENT_MISMATCH의 actual은 정산 값과 settlementId (종료 시각 null은 null로)")
    void mismatchDescribesSettlement() {
        List<DetectedSellerOrderMismatch> found = SellerOrderSettlementReconciler.reconcile(
                List.of(target(1L, "PURCHASE_CONFIRMED", "30000", "3000", "0")),
                Map.of(1L, new SellerOrderSettlement(55L, 1L, new BigDecimal("29000"), null, BigDecimal.ZERO, null)),
                List.of());

        assertThat(found.getFirst().actual()).isEqualTo(
                "PURCHASE_CONFIRMED 판매액 29000, 배송비 null, 판매자 부담금 0, 종료 시각 null, settlementId=55");
    }

    @Test
    @DisplayName("고아 후보 중 market 응답에 없는 판매자 주문만 ORPHAN_SETTLEMENT")
    void orphanSettlement() {
        SellerOrderSettlement inMarket = settlement(1L, "30000", "3000", "0", CLOSED_AT);
        SellerOrderSettlement orphan = settlement(2L, "30000", "3000", "0", CLOSED_AT);

        List<DetectedSellerOrderMismatch> found = SellerOrderSettlementReconciler.reconcile(
                List.of(target(1L, "PURCHASE_CONFIRMED", "30000", "3000", "0")), Map.of(1L, inMarket),
                List.of(inMarket, orphan));

        assertThat(found).singleElement().satisfies(mismatch -> {
            assertThat(mismatch.sellerOrderId()).isEqualTo(2L);
            assertThat(mismatch.type()).isEqualTo(SellerOrderMismatchType.ORPHAN_SETTLEMENT);
            assertThat(mismatch.expected()).isEqualTo("market 종료 기록 있음");
            assertThat(mismatch.actual()).startsWith("market 종료 기록 없음, PURCHASE_CONFIRMED 판매액 30000");
        });
    }

    private static SettlementTarget target(long sellerOrderId, String type, String saleAmount, String shippingFee,
                                           String sellerBurdenAmount) {
        return new SettlementTarget(sellerOrderId, 7L, type, new BigDecimal(saleAmount), new BigDecimal(shippingFee),
                new BigDecimal(sellerBurdenAmount), CLOSED_AT);
    }

    private static SellerOrderSettlement settlement(long sellerOrderId, String saleAmount, String shippingFee,
                                                    String sellerBurdenAmount, LocalDateTime closedAt) {
        return new SellerOrderSettlement(sellerOrderId + 100, sellerOrderId, new BigDecimal(saleAmount),
                shippingFee == null ? null : new BigDecimal(shippingFee), new BigDecimal(sellerBurdenAmount),
                closedAt);
    }
}
