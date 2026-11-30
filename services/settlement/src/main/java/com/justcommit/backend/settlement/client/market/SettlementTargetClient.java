package com.justcommit.backend.settlement.client.market;

import java.time.LocalDateTime;
import java.util.List;

// 판매자 주문 대사가 market의 정산 대상 판매자 주문을 읽는다
public interface SettlementTargetClient {

    // 한 페이지 (size 1~100). 실패하면 InternalApi*Exception, 응답 형식이 틀리면 IllegalStateException
    Page findPage(LocalDateTime from, LocalDateTime to, String cursor, int size);

    // nextCursor: 다음 페이지 요청의 cursor, 마지막 페이지면 null
    record Page(List<SettlementTarget> items, String nextCursor) {
    }
}
