package com.justcommit.backend.market.order.application;

import com.justcommit.backend.common.exception.BusinessException;
import com.justcommit.backend.market.OrderItemStatus;
import com.justcommit.backend.market.OrderStatus;
import com.justcommit.backend.market.SellerOrderAcceptedEvent;
import com.justcommit.backend.market.SellerOrderRejectReason;
import com.justcommit.backend.market.SellerOrderRejectedEvent;
import com.justcommit.backend.market.order.application.OrderCancelTransactions.RefundClaim;
import com.justcommit.backend.market.order.domain.OrderErrorCode;
import com.justcommit.backend.market.order.domain.Orders;
import com.justcommit.backend.market.order.domain.OrdersItem;
import com.justcommit.backend.market.order.domain.SellerOrder;
import com.justcommit.backend.market.order.event.OrderItemCancelled;
import com.justcommit.backend.market.order.infrastructure.OrdersRepository;
import com.justcommit.backend.market.order.infrastructure.SellerOrderRepository;
import com.justcommit.backend.market.order.infrastructure.kafka.SellerOrderEventPublisher;
import com.justcommit.backend.market.shipment.application.ShipmentService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

// 판매자 수락, 거절의 짧은 트랜잭션 (#284, ADR 0013). 거절 환불 REST는 이 클래스 밖, 커밋 뒤에 한다.
// 수락된(일반) 주문상품이 있으면 같은 트랜잭션에서 그 상품만 담은 배송(READY)을 만든다.
// 잠금 순서는 구매자 취소와 같은 주문 → 판매자 주문이라 수락, 거절, 구매자 취소가 동시에 와도 하나씩 처리된다.
// 먼저 처리된 쪽이 수락 대기를 없애므로 늦게 온 수락, 거절은 409다.
// 24시간 자동 거절(#285)도 같은 순서로 잠그되 주문 행은 SKIP LOCKED라, 늦은 쪽이면 예외 없이 건너뛴다.
// 결정 결과는 같은 트랜잭션 마지막에 판매자 주문당 한 번 수락(SellerOrderAccepted) 또는 거절(SellerOrderRejected)로 발행한다 (#288).
// 409나 건너뛰기로 끝나면 발행하지 않고, 409는 롤백이라 Outbox 행도 남지 않는다
@Slf4j
@Component
public class SellerOrderDecisionTransactions {

    private final TransactionTemplate transactionTemplate;
    private final OrdersRepository ordersRepository;
    private final SellerOrderRepository sellerOrderRepository;
    private final OrderCancelTransactions orderCancelTransactions;
    private final ShipmentService shipmentService;
    private final SellerOrderEventPublisher sellerOrderEventPublisher;

    public SellerOrderDecisionTransactions(PlatformTransactionManager transactionManager,
                                           OrdersRepository ordersRepository,
                                           SellerOrderRepository sellerOrderRepository,
                                           OrderCancelTransactions orderCancelTransactions,
                                           ShipmentService shipmentService,
                                           SellerOrderEventPublisher sellerOrderEventPublisher) {
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.ordersRepository = ordersRepository;
        this.sellerOrderRepository = sellerOrderRepository;
        this.orderCancelTransactions = orderCancelTransactions;
        this.shipmentService = shipmentService;
        this.sellerOrderEventPublisher = sellerOrderEventPublisher;
    }

    // 수락: 남은 수락 대기 주문상품을 모두 일반으로 바꾸고 배송을 만든다
    public void accept(Long sellerId, Long sellerOrderId) {
        transactionTemplate.executeWithoutResult(status -> {
            Locked locked = lock(sellerId, sellerOrderId);
            List<OrdersItem> pending = pendingItems(locked.sellerOrder());
            pending.forEach(OrdersItem::accept);
            createShipment(locked.sellerOrder());
            log.info("판매자 수락: sellerOrderId={}, items={}", sellerOrderId, pending.size());
            publishAccepted(locked, 0, LocalDateTime.now());
        });
    }

    // 거절: 고른 주문상품은 판매자 거절(SELLER)로 바로 환불할 취소 중, 나머지 수락 대기는 일반(수락)으로 바꾼다.
    // 판매자 주문 전부가 취소 흐름에 들어가면 배송 없이 배송비도 환불하고, 수락된 상품이 남으면 그 상품만 배송한다.
    // 커밋 뒤 부를 환불 건을 돌려준다
    public List<RefundClaim> reject(Long sellerId, Long sellerOrderId, List<Long> orderItemIds) {
        return transactionTemplate.execute(status -> {
            Locked locked = lock(sellerId, sellerOrderId);
            SellerOrder sellerOrder = locked.sellerOrder();
            Set<Long> rejectIds = new HashSet<>(orderItemIds);
            Set<Long> ownIds = new HashSet<>(sellerOrder.getItems().stream().map(OrdersItem::getId).toList());
            if (!ownIds.containsAll(rejectIds)) {
                throw new BusinessException(OrderErrorCode.INVALID_REJECT_ITEMS);
            }
            List<OrdersItem> pending = pendingItems(sellerOrder);
            // 고른 상품이 이미 구매자 취소 등으로 수락 대기가 아니면 늦게 온 거절이다
            if (!pending.stream().map(OrdersItem::getId).toList().containsAll(rejectIds)) {
                throw new BusinessException(OrderErrorCode.SELLER_ORDER_NOT_ACCEPTABLE);
            }

            LocalDateTime now = LocalDateTime.now();
            List<RefundClaim> claims = orderCancelTransactions.cancelBeforeAccept(locked.order(), sellerOrder,
                    item -> rejectIds.contains(item.getId()), OrderItemCancelled.CancelReason.SELLER, now);
            sellerOrder.getItems().stream()
                    .filter(item -> item.getStatus() == OrderItemStatus.ACCEPT_PENDING)
                    .forEach(OrdersItem::accept);
            boolean anyAccepted = sellerOrder.getItems().stream()
                    .anyMatch(item -> item.getStatus() == OrderItemStatus.NORMAL);
            if (anyAccepted) {
                createShipment(sellerOrder);
            }
            log.info("판매자 거절: sellerOrderId={}, rejected={}, accepted={}", sellerOrderId, rejectIds.size(),
                    pending.size() - rejectIds.size());
            // 수락된 상품이 남으면 일부 거절(수락 알림에 이번에 거절한 수), 남지 않으면 판매자 주문 전부 거절
            if (anyAccepted) {
                publishAccepted(locked, rejectIds.size(), now);
            } else {
                publishRejected(locked.order(), sellerOrder, SellerOrderRejectReason.SELLER, now);
            }
            return claims;
        });
    }

    // 자동 거절 (#285): 수락 마감이 지난 판매자 주문의 남은 수락 대기 주문상품을 모두 자동 거절(AUTO)로 바로 환불할 취소 중으로 바꾼다.
    // 배송은 만들지 않는다. 판매자 주문 전부가 취소 흐름이면 배송비 환불도 함께 돌려준다 (cancelBeforeAccept).
    // 주문 행은 SKIP LOCKED로 잡아 다른 파드나 수락, 거절, 구매자 취소가 잡고 있으면 기다리지 않고 건너뛴다.
    // 판매자 주문은 주문을 잡은 뒤 기다려서 잠근다 (판매자 주문에 SKIP LOCKED를 걸면 잠금 순서가 깨짐).
    // 잠근 뒤 결제 완료, 수락 대기, 마감 경과를 다시 보고 하나라도 아니면 먼저 처리된 쪽이 이긴 것이라 빈 목록이다
    public List<RefundClaim> autoReject(Long sellerOrderId) {
        return transactionTemplate.execute(status -> {
            Long orderId = sellerOrderRepository.findOrderIdById(sellerOrderId).orElse(null);
            if (orderId == null) {
                return List.<RefundClaim>of();
            }
            Orders order = ordersRepository.findByIdForUpdateSkipLocked(orderId).orElse(null);
            if (order == null || order.getStatus() != OrderStatus.PAID) {
                return List.<RefundClaim>of();
            }
            SellerOrder sellerOrder = sellerOrderRepository.findLockedById(sellerOrderId).orElse(null);
            LocalDateTime now = LocalDateTime.now();
            if (sellerOrder == null || sellerOrder.getPaidAt() == null
                    || sellerOrder.getPaidAt().plus(SellerOrder.ACCEPT_WINDOW).isAfter(now)
                    || sellerOrder.getItems().stream().noneMatch(item -> item.getStatus() == OrderItemStatus.ACCEPT_PENDING)) {
                return List.<RefundClaim>of();
            }
            List<RefundClaim> claims = orderCancelTransactions.cancelBeforeAccept(order, sellerOrder,
                    item -> item.getStatus() == OrderItemStatus.ACCEPT_PENDING, OrderItemCancelled.CancelReason.AUTO, now);
            log.info("자동 거절: sellerOrderId={}, items={}", sellerOrderId, claims.size());
            if (!claims.isEmpty()) {
                publishRejected(order, sellerOrder, SellerOrderRejectReason.AUTO, now);
            }
            return claims;
        });
    }

    private void publishAccepted(Locked locked, int rejectedItemCount, LocalDateTime acceptedAt) {
        SellerOrder sellerOrder = locked.sellerOrder();
        sellerOrderEventPublisher.publishAfterCommit(new SellerOrderAcceptedEvent(locked.order().getId(),
                sellerOrder.getId(), sellerOrder.getSellerId(), locked.order().getBuyerId(), rejectedItemCount,
                acceptedAt, OrdersItem.summaryOf(sellerOrder.getItems().stream()
                        .filter(item -> item.getStatus() == OrderItemStatus.NORMAL).toList())));
    }

    // 거절된 상품 = 판매자 · 자동 거절로 취소 흐름에 들어간 주문상품 (구매자가 먼저 취소한 상품은 빼고)
    private void publishRejected(Orders order, SellerOrder sellerOrder, SellerOrderRejectReason reason,
                                 LocalDateTime rejectedAt) {
        List<OrdersItem> rejected = sellerOrder.getItems().stream()
                .filter(item -> item.isInCancellation()
                        && item.cancelReasonOrBuyer() != OrderItemCancelled.CancelReason.BUYER)
                .toList();
        sellerOrderEventPublisher.publishAfterCommit(new SellerOrderRejectedEvent(order.getId(), sellerOrder.getId(),
                sellerOrder.getSellerId(), order.getBuyerId(), reason, rejectedAt, OrdersItem.summaryOf(rejected)));
    }

    // 수락된(일반) 주문상품만 담는다. 구매자가 수락 전에 취소한 상품, 거절한 상품은 빠진다
    private void createShipment(SellerOrder sellerOrder) {
        shipmentService.createShipment(sellerOrder.getId(), sellerOrder.getItems().stream()
                .filter(item -> item.getStatus() == OrderItemStatus.NORMAL)
                .map(OrdersItem::getProductName)
                .toList());
    }

    // 주문 → 판매자 주문 순으로 잠근다. 본인 판매자 주문이 아니면 없는 것으로 본다
    private Locked lock(Long sellerId, Long sellerOrderId) {
        Long orderId = sellerOrderRepository.findOrderIdById(sellerOrderId).orElseThrow(()
                -> new BusinessException(OrderErrorCode.SELLER_ORDER_NOT_FOUND));
        Orders order = ordersRepository.findLockedById(orderId).orElseThrow(()
                -> new BusinessException(OrderErrorCode.SELLER_ORDER_NOT_FOUND));
        SellerOrder sellerOrder = sellerOrderRepository.findLockedById(sellerOrderId).orElseThrow(()
                -> new BusinessException(OrderErrorCode.SELLER_ORDER_NOT_FOUND));
        if (!sellerOrder.getSellerId().equals(sellerId)) {
            throw new BusinessException(OrderErrorCode.SELLER_ORDER_NOT_FOUND);
        }
        if (order.getStatus() != OrderStatus.PAID) {
            throw new BusinessException(OrderErrorCode.SELLER_ORDER_NOT_ACCEPTABLE);
        }
        return new Locked(order, sellerOrder);
    }

    // 수락 대기 주문상품. 하나도 없으면 이미 수락, 거절, 구매자 취소로 처리된 판매자 주문이다
    private static List<OrdersItem> pendingItems(SellerOrder sellerOrder) {
        List<OrdersItem> pending = sellerOrder.getItems().stream()
                .filter(item -> item.getStatus() == OrderItemStatus.ACCEPT_PENDING)
                .toList();
        if (pending.isEmpty()) {
            throw new BusinessException(OrderErrorCode.SELLER_ORDER_NOT_ACCEPTABLE);
        }
        return pending;
    }

    private record Locked(Orders order, SellerOrder sellerOrder) {
    }
}
