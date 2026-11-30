package com.justcommit.backend.settlement.client.market;

import com.justcommit.backend.common.response.ApiResponse;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.service.annotation.GetExchange;
import org.springframework.web.service.annotation.HttpExchange;

import java.util.List;

@HttpExchange
public interface MarketInternalApi {

    // 판매자 주문 대사: 판매자 주문 종료 시각(confirmedAt)이 [from, to)인 판매자 주문 (docs/reference/internal-apis.md).
    // from, to는 ISO 시각 문자열. cursor는 앞 페이지의 nextCursor를 그대로 넘기고 처음이면 null, size는 1~100
    @GetExchange("/internal/v1/sellerOrders/settlementTargets")
    ApiResponse<SettlementTargetPage> findSettlementTargets(
            @RequestParam("from") String from,
            @RequestParam("to") String to,
            @RequestParam(value = "cursor", required = false) String cursor,
            @RequestParam("size") int size
    );

    // nextCursor: 다음 페이지 요청의 cursor, 마지막 페이지면 null
    record SettlementTargetPage(List<SettlementTarget> items, String nextCursor) {}
}
