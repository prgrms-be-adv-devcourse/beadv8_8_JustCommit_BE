package com.justcommit.backend.settlement.application.sellerorderreconciliation;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;

// 판매자 주문 대사 설정. 값의 원본은 docs/reference/schedulers.md 「판매자 주문 대사」
// 실행 시각(cron)과 끄기(enabled)는 스케줄러 애너테이션이 같은 키를 직접 읽는다
@ConfigurationProperties("custom.settlement.seller-order-reconciliation")
public record SellerOrderReconciliationProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue("0 50 9 * * *") String cron,
        // 판매자 주문 종료 시각이 [실행 시각 - lookback, 실행 시각 - grace)인 판매자 주문과 정산을 본다.
        // 하루 1번 돌므로 2일이면 회차끼리 하루가 겹쳐 grace로 미룬 주문도 다음 회차가 본다
        @DefaultValue("2d") Duration lookback,
        // 이 시간 안에 끝난 판매자 주문은 다음 회차로 미룬다 (Outbox 재전송, Kafka 소비 재시도로 정산이 늦게 생기는 것 대비)
        @DefaultValue("30m") Duration grace,
        // market 정산 대상 조회 한 페이지 크기 (market API 상한 100)
        @DefaultValue("100") int pageSize
) {

    static final int MAX_PAGE_SIZE = 100;

    public SellerOrderReconciliationProperties {
        if (pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("settlement.seller-order-reconciliation.page-size는 1 이상 100 이하여야 합니다.");
        }
        requirePositive(lookback, "lookback");
        requirePositive(grace, "grace");
        if (grace.compareTo(lookback) >= 0) {
            throw new IllegalArgumentException("settlement.seller-order-reconciliation.grace는 lookback보다 짧아야 합니다.");
        }
    }

    private static void requirePositive(Duration value, String name) {
        if (value == null || value.isNegative() || value.isZero()) {
            throw new IllegalArgumentException("settlement.seller-order-reconciliation." + name + "는 0보다 커야 합니다.");
        }
    }
}
