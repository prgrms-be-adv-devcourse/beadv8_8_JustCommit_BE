package com.justcommit.backend.settlement.application.sellerorderreconciliation;

import com.justcommit.backend.settlement.client.market.SettlementTarget;
import com.justcommit.backend.settlement.domain.reconciliation.SellerOrderMismatchType;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

// market의 종료된 판매자 주문과 정산을 sellerOrderId로 비교한다 (docs/flows/confirm-settlement.md 「판매자 주문 대사」).
//   MISSING_SETTLEMENT:  market에 있는데 정산이 없음
//   SETTLEMENT_MISMATCH: 종류, 판매액, 배송비, 판매자 부담금 중 하나라도 다름 (판매자 주문당 한 건)
//   ORPHAN_SETTLEMENT:   판매자 주문 종료 시각이 기간 안인 정산인데 market 응답에 없음
// 기간과 유예 시간은 호출하는 쪽이 market 조회와 고아 후보 조회에 같은 [from, to)로 이미 적용했다
public final class SellerOrderSettlementReconciler {

    static final String NO_SETTLEMENT = "정산 없음";
    static final String MARKET_CLOSED = "market 종료 기록 있음";
    static final String NO_MARKET_RECORD = "market 종료 기록 없음";

    private SellerOrderSettlementReconciler() {
    }

    // targets: market 응답 전부, settlementsBySellerOrderId: targets의 정산(기간 조건 없음), closedInWindow: 고아 후보
    public static List<DetectedSellerOrderMismatch> reconcile(Collection<SettlementTarget> targets,
                                                              Map<Long, SellerOrderSettlement> settlementsBySellerOrderId,
                                                              Collection<SellerOrderSettlement> closedInWindow) {
        List<DetectedSellerOrderMismatch> mismatches = new ArrayList<>();
        Set<Long> marketIds = new HashSet<>();
        for (SettlementTarget target : targets) {
            marketIds.add(target.sellerOrderId());
            SellerOrderSettlement settlement = settlementsBySellerOrderId.get(target.sellerOrderId());
            if (settlement == null) {
                mismatches.add(new DetectedSellerOrderMismatch(target.sellerOrderId(),
                        SellerOrderMismatchType.MISSING_SETTLEMENT, describe(target), NO_SETTLEMENT));
            } else if (!matches(target, settlement)) {
                mismatches.add(new DetectedSellerOrderMismatch(target.sellerOrderId(),
                        SellerOrderMismatchType.SETTLEMENT_MISMATCH, describe(target), describe(settlement)));
            }
        }
        for (SellerOrderSettlement settlement : closedInWindow) {
            if (!marketIds.contains(settlement.sellerOrderId())) {
                mismatches.add(new DetectedSellerOrderMismatch(settlement.sellerOrderId(),
                        SellerOrderMismatchType.ORPHAN_SETTLEMENT, MARKET_CLOSED,
                        NO_MARKET_RECORD + ", " + describe(settlement)));
            }
        }
        return mismatches;
    }

    static boolean matches(SettlementTarget target, SellerOrderSettlement settlement) {
        return Objects.equals(target.type(), settlement.type())
                && sameAmount(target.saleAmount(), settlement.saleAmount())
                && sameAmount(target.shippingFee(), settlement.shippingFee())
                && sameAmount(target.sellerBurdenAmount(), settlement.sellerBurdenAmount());
    }

    // 금액은 scale과 상관없이 값으로 비교한다. 한쪽만 null이면 다름 (옛 토픽으로 만든 정산의 배송비 null 등)
    private static boolean sameAmount(BigDecimal expected, BigDecimal actual) {
        if (expected == null || actual == null) {
            return expected == actual;
        }
        return expected.compareTo(actual) == 0;
    }

    private static String describe(SettlementTarget target) {
        return target.type() + " " + amounts(target.saleAmount(), target.shippingFee(), target.sellerBurdenAmount())
                + ", 종료 시각 " + format(target.confirmedAt());
    }

    private static String describe(SellerOrderSettlement settlement) {
        return settlement.type() + " " + amounts(settlement.saleAmount(), settlement.shippingFee(),
                settlement.sellerBurdenAmount())
                + ", 종료 시각 " + format(settlement.sellerOrderClosedAt())
                + ", settlementId=" + settlement.settlementId();
    }

    private static String amounts(BigDecimal saleAmount, BigDecimal shippingFee, BigDecimal sellerBurdenAmount) {
        return "판매액 " + format(saleAmount) + ", 배송비 " + format(shippingFee) + ", 판매자 부담금 "
                + format(sellerBurdenAmount);
    }

    private static String format(BigDecimal amount) {
        return amount == null ? "null" : amount.stripTrailingZeros().toPlainString();
    }

    private static String format(LocalDateTime time) {
        return time == null ? "null" : time.toString();
    }
}
