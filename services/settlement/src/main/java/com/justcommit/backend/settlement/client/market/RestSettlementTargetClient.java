package com.justcommit.backend.settlement.client.market;

import com.justcommit.backend.common.response.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

@Component
@RequiredArgsConstructor
public class RestSettlementTargetClient implements SettlementTargetClient {

    private final MarketInternalApi marketInternalApi;

    // 시각은 ISO 문자열로 직접 만들어 보낸다 (LocalDateTime을 그대로 넘기면 변환기의 지역 형식으로 나갈 수 있음).
    // 응답 본문, data, items가 비면 이번 회차를 비교할 수 없으므로 실패로 본다 (빈 결과는 items = [])
    @Override
    public Page findPage(LocalDateTime from, LocalDateTime to, String cursor, int size) {
        ApiResponse<MarketInternalApi.SettlementTargetPage> response = marketInternalApi.findSettlementTargets(
                DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(from), DateTimeFormatter.ISO_LOCAL_DATE_TIME.format(to),
                cursor, size);
        if (response == null || response.data() == null || response.data().items() == null) {
            throw new IllegalStateException("market 정산 대상 응답에 items가 없습니다.");
        }
        return new Page(response.data().items(), response.data().nextCursor());
    }
}
