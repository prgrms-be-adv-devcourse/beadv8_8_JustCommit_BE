-- settlement V9: 판매자 주문 종료 시각 (#659)
-- market이 정산 이벤트(PurchaseConfirmed.confirmedAt, SellerOrderReturned.returnedAt)에 넣은 종료 시각을 그대로 저장한다.
-- 판매자 주문 대사가 고아 정산(market에 종료 기록이 없는 정산)을 market과 같은 종료 시각 기준으로 찾는다.
-- 기존 정산은 null로 둔다 (백필 없음). null인 정산은 고아 판단에서 빠진다.
-- 이름은 settled_at을 피한다: V3에서 completed_at으로 바꾼 칸이고, market이 읽는 응답 settledAt은 지급 완료 시각이다

alter table settlement add column seller_order_closed_at timestamp(6);

-- 판매자 주문 대사의 고아 후보 조회: seller_order_closed_at이 기간 [from, to) 안인 정산
create index idx_settlement_seller_order_closed_at on settlement (seller_order_closed_at)
    where seller_order_closed_at is not null;
