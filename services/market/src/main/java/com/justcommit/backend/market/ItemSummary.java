package com.justcommit.backend.market;

import java.util.List;

// 알림 · 택배 예약에 쓰는 상품 요약: 첫 상품명 또는 「첫 상품명 외 N건」 (ADR 0038, #755).
// 주문 이벤트 · 정산 이벤트 · 배송이 같은 문구를 쓰도록 한 곳에서 만든다
public final class ItemSummary {

    private ItemSummary() {
    }

    // 상품이 없으면 null (알림은 요약 없이 만든다)
    public static String of(List<String> productNames) {
        if (productNames == null || productNames.isEmpty()) {
            return null;
        }
        String first = productNames.getFirst();
        return productNames.size() == 1 ? first : first + " 외 " + (productNames.size() - 1) + "건";
    }
}
