package com.justcommit.backend.market.order.application;

import com.justcommit.backend.common.exception.BusinessException;
import com.justcommit.backend.common.response.PagingResponse;
import com.justcommit.backend.market.OrderQuery;
import com.justcommit.backend.market.OrderResult;
import com.justcommit.backend.market.OrderShippingInfo;
import com.justcommit.backend.market.OrderItemStatus;
import com.justcommit.backend.market.OrderReviewTarget;
import com.justcommit.backend.market.OrderStatus;
import com.justcommit.backend.market.ReviewableSellerOrder;
import com.justcommit.backend.market.OrdersItemResult;
import com.justcommit.backend.market.SellerOrderResult;
import com.justcommit.backend.market.SellerOrderReviewInfo;
import com.justcommit.backend.market.ShipmentQuery;
import com.justcommit.backend.market.ShipmentResult;
import com.justcommit.backend.market.order.domain.OrderErrorCode;
import com.justcommit.backend.market.order.domain.Orders;
import com.justcommit.backend.market.order.domain.OrdersItem;
import com.justcommit.backend.market.order.domain.ReturnRequest;
import com.justcommit.backend.market.order.domain.SellerOrder;
import com.justcommit.backend.market.order.infrastructure.OrdersItemRepository;
import com.justcommit.backend.market.order.infrastructure.OrdersRepository;
import com.justcommit.backend.market.order.infrastructure.ReturnRequestRepository;
import com.justcommit.backend.market.order.infrastructure.SellerOrderProductName;
import com.justcommit.backend.market.order.infrastructure.SellerOrderRepository;
import com.justcommit.backend.market.order.presentation.OrderDetailResponse;
import com.justcommit.backend.market.order.presentation.OrderListRequest;
import com.justcommit.backend.market.order.presentation.OrderResponse;
import com.justcommit.backend.market.order.presentation.SellerOrderDetailResponse;
import com.justcommit.backend.market.order.presentation.SellerOrderResponse;
import com.justcommit.backend.market.client.member.MemberQuery;
import com.justcommit.backend.market.client.product.ProductQuery;
import com.justcommit.backend.market.client.product.ProductResult;
import com.justcommit.backend.market.client.settlement.SellerOrderSettlement;
import com.justcommit.backend.market.client.settlement.SettlementQuery;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class OrderReadService implements OrderQuery {

    private final OrdersRepository ordersRepository;
    private final SellerOrderRepository sellerOrderRepository;
    private final OrdersItemRepository ordersItemRepository;
    private final MemberQuery memberQuery;
    private final ShipmentQuery shipmentQuery;
    private final SettlementQuery settlementQuery;
    private final ProductQuery productQuery;
    private final ReturnRequestRepository returnRequestRepository;

    public PagingResponse<OrderResponse> buyerOrders(Long buyerId, OrderListRequest request) {
        Page<Orders> page = ordersRepository.findByBuyerId(buyerId, request.toPageable());
        List<Long> orderIds = page.getContent().stream().map(Orders::getId).toList();
        Map<Long, OrdersItem> firstItems = new HashMap<>();
        if (!orderIds.isEmpty()) {
            for (OrdersItem item : ordersItemRepository.findByOrderIds(orderIds)) {
                firstItems.putIfAbsent(item.getSellerOrder().getOrder().getId(), item);
            }
        }
        Map<Long, String> thumbnails = thumbnailsByProduct(
                firstItems.values().stream().map(OrdersItem::getProductId).toList());
        return PagingResponse.from(page.map(order -> {
            OrdersItem firstItem = firstItems.get(order.getId());
            return new OrderResponse(order.getId(), order.getOrderNo(), order.getTotalAmount(), order.getItemCount(),
                    order.getStatus(), firstItem == null ? null : firstItem.getProductName(),
                    firstItem == null ? null : thumbnails.get(firstItem.getProductId()), order.getCreatedAt());
        }));
    }

    public OrderDetailResponse buyerOrder(Long buyerId, Long orderId) {
        Orders order = ordersRepository.findByIdAndBuyerId(orderId, buyerId)
                .orElseThrow(() -> new BusinessException(OrderErrorCode.ORDER_NOT_FOUND));
        List<SellerOrder> sellerOrderEntities = sellerOrderRepository.findByOrder_Id(order.getId());
        List<Long> sellerOrderIds = sellerOrderEntities.stream().map(SellerOrder::getId).toList();
        Map<Long, List<OrdersItemResult>> items = itemsBySellerOrder(sellerOrderIds);
        Map<Long, ShipmentResult> shipments = shipmentsBySellerOrder(sellerOrderIds);
        Map<Long, ReturnTimeline> returns = returnTimelinesByItem(sellerOrderIds);
        Map<Long, String> thumbnails = thumbnailsByProduct(items.values().stream()
                .flatMap(List::stream).map(OrdersItemResult::productId).toList());
        Set<Long> withdrawnSellerIds = memberQuery.getWithdrawnIds(
                sellerOrderEntities.stream().map(SellerOrder::getSellerId).distinct().toList());
        List<OrderDetailResponse.SellerOrderDetail> sellerOrders = sellerOrderEntities.stream()
                .map(sellerOrder -> toBuyerDetail(toResult(sellerOrder, items, shipments), order.getStatus(),
                        shipments.get(sellerOrder.getId()), thumbnails, returns,
                        withdrawnSellerIds.contains(sellerOrder.getSellerId())))
                .toList();
        return new OrderDetailResponse(order.getId(), order.getOrderNo(), order.getTotalAmount(),
                order.getItemCount(), order.getStatus(), order.getCreatedAt(), order.getRecipientName(),
                order.getRecipientPhone(), order.getZipcode(), order.getShipAddress1(), order.getShipAddress2(),
                sellerOrders);
    }

    public PagingResponse<SellerOrderResponse> sellerOrders(Long sellerId, OrderListRequest request) {
        Page<SellerOrder> page = sellerOrderRepository.findBySellerId(sellerId, request.toPageable());
        List<Long> sellerOrderIds = page.getContent().stream().map(SellerOrder::getId).toList();
        Map<Long, OrdersItem> firstItems = new HashMap<>();
        Map<Long, Integer> itemCounts = new HashMap<>();
        Set<Long> acceptPending = new HashSet<>();
        Set<Long> returnRequested = new HashSet<>();
        // 반품 진행 상태 (#626): 위와 같은 주문상품 목록으로 계산해 쿼리를 늘리지 않는다
        Map<Long, SellerOrderResponse.ReturnStatus> returnStatuses = new HashMap<>();
        Map<Long, Integer> returnItemCounts = new HashMap<>();
        Map<Long, ShipmentResult> shipments = shipmentsBySellerOrder(sellerOrderIds);
        if (!sellerOrderIds.isEmpty()) {
            for (OrdersItem item : ordersItemRepository.findBySellerOrderIds(sellerOrderIds)) {
                Long id = item.getSellerOrder().getId();
                firstItems.putIfAbsent(id, item);
                itemCounts.merge(id, 1, Integer::sum);
                if (item.getStatus() == OrderItemStatus.ACCEPT_PENDING) {
                    acceptPending.add(id);
                }
                if (item.getStatus() == OrderItemStatus.RETURN_REQUESTED) {
                    returnRequested.add(id);
                }
                SellerOrderResponse.ReturnStatus returnStatus = SellerOrderResponse.ReturnStatus.from(item.getStatus());
                if (returnStatus != null) {
                    returnStatuses.merge(id, returnStatus, SellerOrderResponse.ReturnStatus::lessProgressed);
                    returnItemCounts.merge(id, 1, Integer::sum);
                }
            }
        }
        Map<Long, String> thumbnails = thumbnailsByProduct(
                firstItems.values().stream().map(OrdersItem::getProductId).toList());
        Map<Long, ReturnRequest> earliestReturns = earliestPendingReturns(sellerOrderIds);
        return PagingResponse.from(page.map(sellerOrder -> {
            Orders order = sellerOrder.getOrder();
            ShipmentResult shipment = shipments.get(sellerOrder.getId());
            OrdersItem firstItem = firstItems.get(sellerOrder.getId());
            // 판매자 주문마다 items를 다시 읽지 않도록 위에서 읽은 주문상품으로 수락 마감을 정한다
            LocalDateTime acceptDeadline = acceptPending.contains(sellerOrder.getId()) && sellerOrder.getPaidAt() != null
                    ? sellerOrder.getPaidAt().plus(SellerOrder.ACCEPT_WINDOW) : null;
            ReturnRequest earliestReturn = earliestReturns.get(sellerOrder.getId());
            return new SellerOrderResponse(sellerOrder.getId(), order.getId(), order.getOrderNo(),
                    sellerOrder.getTotalAmount(), sellerOrder.getConfirmedAt(),
                    itemCounts.getOrDefault(sellerOrder.getId(), 0), order.getStatus(),
                    shipment == null ? null : shipment.status(),
                    firstItem == null ? null : firstItem.getProductName(),
                    firstItem == null ? null : thumbnails.get(firstItem.getProductId()),
                    sellerOrder.getCreatedAt(), acceptDeadline != null, acceptDeadline,
                    returnRequested.contains(sellerOrder.getId()),
                    earliestReturn == null ? null : earliestReturn.getRequestedAt(),
                    earliestReturn == null ? null : earliestReturn.responseDeadline(),
                    returnStatuses.get(sellerOrder.getId()),
                    returnItemCounts.getOrDefault(sellerOrder.getId(), 0));
        }));
    }

    // 판매자 주문마다 응답 전(REQUESTED) 반품 신청 중 응답 마감이 가장 이른 것. 판매자 주문 id 목록으로 한 번에 읽는다
    private Map<Long, ReturnRequest> earliestPendingReturns(List<Long> sellerOrderIds) {
        if (sellerOrderIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, ReturnRequest> result = new HashMap<>();
        for (ReturnRequest returnRequest : returnRequestRepository.findBySellerOrderIdIn(sellerOrderIds)) {
            if (!returnRequest.isRequested()) {
                continue;
            }
            result.merge(returnRequest.getSellerOrderId(), returnRequest, (current, candidate) ->
                    candidate.responseDeadline().isBefore(current.responseDeadline()) ? candidate : current);
        }
        return result;
    }

    public SellerOrderDetailResponse sellerOrder(Long sellerId, Long sellerOrderId) {
        SellerOrder sellerOrder = sellerOrderRepository.findByIdAndSellerId(sellerOrderId, sellerId)
                .orElseThrow(() -> new BusinessException(OrderErrorCode.SELLER_ORDER_NOT_FOUND));
        Orders order = sellerOrder.getOrder();
        List<OrdersItemResult> orderItems = itemsBySellerOrder(List.of(sellerOrderId))
                .getOrDefault(sellerOrderId, List.of());
        Map<Long, String> thumbnails = thumbnailsByProduct(orderItems.stream().map(OrdersItemResult::productId).toList());
        Map<Long, ReturnTimeline> returns = returnTimelinesByItem(List.of(sellerOrderId));
        List<SellerOrderDetailResponse.Item> items = orderItems.stream()
                .map(item -> SellerOrderDetailResponse.Item.of(item, thumbnails.get(item.productId()),
                        returns.get(item.id())))
                .toList();
        ShipmentResult shipment = shipmentQuery.findBySellerOrderId(sellerOrderId);
        SellerOrderSettlement settlement = settlementQuery.getSettlement(sellerOrderId);
        return new SellerOrderDetailResponse(sellerOrderId, order.getId(), order.getOrderNo(),
                sellerOrder.getTotalAmount(), sellerOrder.getShippingFee(),
                order.getStatus(), shipment == null ? null : shipment.status(),
                shipment == null ? null : shipment.trackingNo(),
                shipment == null ? null : shipment.bookedAt(),
                shipment == null ? null : shipment.pickedUpAt(),
                shipment == null ? null : shipment.inTransitAt(),
                shipment == null ? null : shipment.deliveredAt(),
                sellerOrder.getConfirmedAt(),
                settlement.status(), settlement.settledAt(), sellerOrder.getCreatedAt(),
                memberQuery.getNicknames(List.of(order.getBuyerId())).get(order.getBuyerId()),
                order.getRecipientName(), order.getRecipientPhone(),
                order.getZipcode(), order.getShipAddress1(), order.getShipAddress2(), items,
                sellerOrder.acceptDeadline());
    }

    @Override
    public OrderResult getOrder(Long orderId) {
        Orders order = ordersRepository.findById(orderId)
                .orElseThrow(() -> new BusinessException(OrderErrorCode.ORDER_NOT_FOUND));
        return new OrderResult(order.getId(), order.getBuyerId(), sellerResults(orderId), order.getTotalAmount(),
                order.getRecipientName(), order.getRecipientPhone(), order.getZipcode(),
                order.getShipAddress1(), order.getShipAddress2(), order.getItemCount(), order.getStatus());
    }

    @Override
    public SellerOrderResult getSellerOrder(Long sellerOrderId) {
        SellerOrder sellerOrder = sellerOrderRepository.findById(sellerOrderId)
                .orElseThrow(() -> new BusinessException(OrderErrorCode.SELLER_ORDER_NOT_FOUND));
        return toResult(sellerOrder, itemsBySellerOrder(List.of(sellerOrderId)),
                shipmentsBySellerOrder(List.of(sellerOrderId)));
    }

    @Override
    public OrderShippingInfo getShippingInfo(Long sellerOrderId) {
        SellerOrder sellerOrder = sellerOrderRepository.findById(sellerOrderId)
                .orElseThrow(() -> new BusinessException(OrderErrorCode.SELLER_ORDER_NOT_FOUND));
        Orders order = sellerOrder.getOrder();
        return new OrderShippingInfo(order.getId(), order.getBuyerId(), sellerOrder.getSellerId(),
                sellerOrder.getShippingFee(), order.getRecipientName(), order.getRecipientPhone(),
                order.getShipAddress1(), order.getShipAddress2());
    }

    @Override
    public List<Long> getRecentConfirmedProductIds(Long buyerId, LocalDateTime since, int limit) {
        return ordersItemRepository.findRecentProductIdsByBuyer(buyerId, OrderItemStatus.CONFIRMED, since,
                PageRequest.of(0, limit));
    }

    // 주문 · 주문상품은 지연 로딩이라 이 트랜잭션(클래스의 readOnly) 안에서 읽고 record로 바꿔 돌려준다
    @Override
    public Optional<SellerOrderReviewInfo> findSellerOrderReviewInfo(Long sellerOrderId) {
        return sellerOrderRepository.findById(sellerOrderId).map(sellerOrder -> {
            Orders order = sellerOrder.getOrder();
            boolean hasConfirmedItem = sellerOrder.getItems().stream()
                    .anyMatch(item -> item.getStatus() == OrderItemStatus.CONFIRMED);
            return new SellerOrderReviewInfo(sellerOrder.getId(), order.getId(), order.getBuyerId(),
                    sellerOrder.getSellerId(), sellerOrder.getConfirmedAt(), hasConfirmedItem);
        });
    }

    @Override
    public List<OrderReviewTarget> findOrderReviewTargets(Long buyerId, Long orderId) {
        return sellerOrderRepository.findOrderReviewTargets(buyerId, orderId, OrderItemStatus.CONFIRMED,
                OrderItemStatus.CANCELLED);
    }

    @Override
    public List<ReviewableSellerOrder> findReviewableSellerOrders(Long buyerId, LocalDateTime confirmedAfter) {
        return sellerOrderRepository.findReviewable(buyerId, confirmedAfter, OrderItemStatus.CONFIRMED);
    }

    @Override
    public Map<Long, LocalDateTime> getOrderedAts(Collection<Long> orderIds) {
        if (orderIds.isEmpty()) {
            return Map.of();
        }
        return ordersRepository.findAllById(orderIds).stream()
                .collect(Collectors.toMap(Orders::getId, Orders::getCreatedAt));
    }

    @Override
    public Map<Long, List<String>> getConfirmedProductNames(Collection<Long> sellerOrderIds) {
        if (sellerOrderIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, List<String>> result = new HashMap<>();
        for (SellerOrderProductName row : ordersItemRepository.findProductNamesBySellerOrderIds(sellerOrderIds,
                OrderItemStatus.CONFIRMED)) {
            result.computeIfAbsent(row.sellerOrderId(), ignored -> new ArrayList<>()).add(row.productName());
        }
        return result;
    }

    @Override
    public List<SellerOrderResult> getSellerOrderBySellerId(Long sellerId) {
        List<SellerOrder> sellerOrders = sellerOrderRepository.findBySellerId(sellerId);
        Map<Long, List<OrdersItemResult>> items = itemsBySellerOrder(
                sellerOrders.stream().map(SellerOrder::getId).toList());
        Map<Long, ShipmentResult> shipments = shipmentsBySellerOrder(
                sellerOrders.stream().map(SellerOrder::getId).toList());
        return sellerOrders.stream().map(sellerOrder -> toResult(sellerOrder, items, shipments)).toList();
    }

    private List<SellerOrderResult> sellerResults(Long orderId) {
        List<SellerOrder> sellerOrders = sellerOrderRepository.findByOrder_Id(orderId);
        Map<Long, List<OrdersItemResult>> items = itemsBySellerOrder(
                sellerOrders.stream().map(SellerOrder::getId).toList());
        Map<Long, ShipmentResult> shipments = shipmentsBySellerOrder(
                sellerOrders.stream().map(SellerOrder::getId).toList());
        return sellerOrders.stream().map(sellerOrder -> toResult(sellerOrder, items, shipments)).toList();
    }

    // 주문 상품의 대표 사진을 한 번에 가져온다. 사진 때문에 주문 조회가 실패하지 않게 실패하면 빈 값으로 둔다.
    private Map<Long, String> thumbnailsByProduct(Collection<Long> productIds) {
        List<Long> ids = productIds.stream().distinct().toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        try {
            return productQuery.getProducts(ids).stream()
                    .filter(product -> product.thumbnailUrl() != null)
                    .collect(Collectors.toMap(ProductResult::productId, ProductResult::thumbnailUrl, (a, b) -> a));
        } catch (RuntimeException e) {
            log.warn("주문 상품 사진 조회 실패: productIds={}", ids, e);
            return Map.of();
        }
    }

    private Map<Long, List<OrdersItemResult>> itemsBySellerOrder(List<Long> sellerOrderIds) {
        if (sellerOrderIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, List<OrdersItemResult>> result = new LinkedHashMap<>();
        for (OrdersItem item : ordersItemRepository.findBySellerOrderIds(sellerOrderIds)) {
            result.computeIfAbsent(item.getSellerOrder().getId(), ignored -> new ArrayList<>())
                    .add(new OrdersItemResult(item.getId(), item.getProductId(), item.getProductName(),
                            item.getPrice(), item.getStatus()));
        }
        return result;
    }

    // 주문상품 id → 반품 정보 (#606). 반품 신청 1번 + 반품 배송 1번으로 읽는다 (N+1 없음). 반품 신청이 없는 주문상품은 빠진다
    Map<Long, ReturnTimeline> returnTimelinesByItem(List<Long> sellerOrderIds) {
        if (sellerOrderIds.isEmpty()) {
            return Map.of();
        }
        List<ReturnRequest> returnRequests = returnRequestRepository.findBySellerOrderIdIn(sellerOrderIds);
        if (returnRequests.isEmpty()) {
            return Map.of();
        }
        List<Long> shipmentIds = returnRequests.stream().map(ReturnRequest::getShipmentId)
                .filter(Objects::nonNull).toList();
        Map<Long, ShipmentResult> returnShipments = shipmentIds.isEmpty()
                ? Map.of() : shipmentQuery.findByShipmentIds(shipmentIds);
        Map<Long, ReturnTimeline> result = new HashMap<>();
        for (ReturnRequest returnRequest : returnRequests) {
            ShipmentResult returnShipment = returnRequest.getShipmentId() == null
                    ? null : returnShipments.get(returnRequest.getShipmentId());
            result.put(returnRequest.getOrderItemId(), ReturnTimeline.of(returnRequest, returnShipment));
        }
        return result;
    }

    private Map<Long, ShipmentResult> shipmentsBySellerOrder(List<Long> sellerOrderIds) {
        if (sellerOrderIds.isEmpty()) {
            return Map.of();
        }
        return shipmentQuery.findBySellerOrderIds(sellerOrderIds);
    }

    private SellerOrderResult toResult(SellerOrder sellerOrder, Map<Long, List<OrdersItemResult>> items,
                                       Map<Long, ShipmentResult> shipments) {
        ShipmentResult shipment = shipments.get(sellerOrder.getId());
        return new SellerOrderResult(sellerOrder.getId(), sellerOrder.getSellerId(),
                items.getOrDefault(sellerOrder.getId(), List.of()), sellerOrder.getTotalAmount(),
                sellerOrder.getConfirmedAt(), sellerOrder.getShippingFee(),
                shipment == null ? null : shipment.shipmentId(),
                shipment == null ? null : shipment.status(),
                shipment == null ? null : shipment.deliveredAt());
    }

    private OrderDetailResponse.SellerOrderDetail toBuyerDetail(SellerOrderResult seller, OrderStatus orderStatus,
                                                                ShipmentResult shipment, Map<Long, String> thumbnails,
                                                                Map<Long, ReturnTimeline> returns,
                                                                boolean sellerWithdrawn) {
        boolean delivered = "DELIVERED".equals(seller.shipmentStatus());
        List<OrderDetailResponse.OrderItemDetail> items = seller.items().stream()
                .map(item -> OrderDetailResponse.OrderItemDetail.of(item,
                        orderStatus == OrderStatus.PAID && delivered && item.status() == OrderItemStatus.NORMAL,
                        thumbnails.get(item.productId()), returns.get(item.id())))
                .toList();
        return new OrderDetailResponse.SellerOrderDetail(seller.id(), seller.sellerId(), sellerWithdrawn, items,
                seller.totalAmount(), seller.confirmedAt(), seller.shippingFee(), seller.shipmentId(),
                seller.shipmentStatus(),
                shipment == null ? null : shipment.bookedAt(),
                shipment == null ? null : shipment.pickedUpAt(),
                shipment == null ? null : shipment.inTransitAt(),
                seller.deliveredAt());
    }
}
