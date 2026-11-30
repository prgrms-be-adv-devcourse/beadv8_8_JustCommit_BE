package com.justcommit.backend.settlement.application.sellerorderreconciliation;

import lombok.RequiredArgsConstructor;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

// 판매자 주문 대사 (docs/reference/schedulers.md 「판매자 주문 대사」)
// 매일 09:50(Asia/Seoul)에 한 번. 정산 대사(09:40)와 시각을 겹치지 않게 둔다. EC2가 09:00~18:00에만 켜져 있다.
// 파드가 여러 개면 ShedLock으로 한 곳에서만 돈다. 끄려면 custom.settlement.seller-order-reconciliation.enabled=false
// (끄면 미실행 알림이 울린다)
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "custom.settlement.seller-order-reconciliation.enabled", havingValue = "true",
        matchIfMissing = true)
public class SellerOrderReconciliationScheduler {

    private final SellerOrderReconciliationService reconciliationService;

    @Scheduled(cron = "${custom.settlement.seller-order-reconciliation.cron:0 50 9 * * *}", zone = "Asia/Seoul")
    @SchedulerLock(name = "sellerOrderReconcile", lockAtLeastFor = "PT1M", lockAtMostFor = "PT30M")
    public void reconcile() {
        reconciliationService.reconcile();
    }
}
