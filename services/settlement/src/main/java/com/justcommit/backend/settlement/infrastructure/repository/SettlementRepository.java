package com.justcommit.backend.settlement.infrastructure.repository;

import com.justcommit.backend.settlement.application.reconciliation.ReconciliationTarget;
import com.justcommit.backend.settlement.application.sellerorderreconciliation.SellerOrderSettlement;
import com.justcommit.backend.settlement.domain.Settlement;
import com.justcommit.backend.settlement.domain.SettlementStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;

public interface SettlementRepository extends JpaRepository<Settlement, Long> {

    Optional<Settlement> findBySellerOrderId(Long sellerOrderId);

    List<Settlement> findBySellerIdOrderByCreatedAtDesc(Long sellerId);

    // 정산 지급 대상 한 건: 다음 시도 시각이 지난 PENDING · FAILED (idx_settlement_payout_due).
    // 다른 실행이 잡고 있는 행은 건너뛴다. 호출한 트랜잭션 안에서 임대한 뒤 바로 커밋한다 (#429)
    @Query(value = """
            SELECT *
              FROM settlement
             WHERE status IN ('PENDING', 'FAILED') AND next_attempt_at <= :now
             ORDER BY next_attempt_at
             LIMIT 1
               FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    Optional<Settlement> findNextPayoutTargetForUpdate(@Param("now") LocalDateTime now);

    // 지급 결과 반영용 행 잠금. 잠근 뒤 상태 · 임대를 확인하고 바꾼다 (중복 반영 방지)
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM Settlement s WHERE s.id = :id")
    Optional<Settlement> findByIdForUpdate(@Param("id") Long id);

    // 지급 지연 감시: createdBefore 전에 만들어졌는데 아직 미지급인 정산 수
    long countByStatusInAndCreatedAtBefore(Collection<SettlementStatus> statuses, LocalDateTime createdBefore);

    // 탈퇴 확인: 판매자의 정산 중 statuses 상태인 것의 수 (idx_settlement_seller_id_created_at의 seller_id로 좁힘)
    long countBySellerIdAndStatusIn(Long sellerId, Collection<SettlementStatus> statuses);

    // 지급 지연 감시: 가장 오래된 미지급 정산
    Optional<Settlement> findFirstByStatusInOrderByCreatedAtAsc(Collection<SettlementStatus> statuses);

    // 정산 대사 대상: PENDING, FAILED는 모두, COMPLETED는 completed_at이 completedSince 이후인 것
    default List<ReconciliationTarget> findReconciliationTargets(LocalDateTime completedSince) {
        return findReconciliationTargets(
                EnumSet.of(SettlementStatus.PENDING, SettlementStatus.FAILED), SettlementStatus.COMPLETED, completedSince);
    }

    @Query("""
            SELECT new com.justcommit.backend.settlement.application.reconciliation.ReconciliationTarget(
                       s.id, s.sellerId, s.status, s.fee, s.sellerBurdenAmount, s.payoutAmount)
              FROM Settlement s
             WHERE s.status IN :unfinished
                OR (s.status = :completed AND s.completedAt >= :completedSince)
             ORDER BY s.id
            """)
    List<ReconciliationTarget> findReconciliationTargets(@Param("unfinished") Collection<SettlementStatus> unfinished,
                                                         @Param("completed") SettlementStatus completed,
                                                         @Param("completedSince") LocalDateTime completedSince);

    // 판매자 주문 대사: market 응답의 판매자 주문들의 정산 (uk_settlement_seller_order_id).
    // 종료 시각 조건이 없어 seller_order_closed_at이 null인 기존 정산도 나온다
    @Query("""
            SELECT new com.justcommit.backend.settlement.application.sellerorderreconciliation.SellerOrderSettlement(
                       s.id, s.sellerOrderId, s.saleAmount, s.shippingFee, s.sellerBurdenAmount, s.sellerOrderClosedAt)
              FROM Settlement s
             WHERE s.sellerOrderId IN :sellerOrderIds
            """)
    List<SellerOrderSettlement> findSellerOrderSettlements(@Param("sellerOrderIds") Collection<Long> sellerOrderIds);

    // 판매자 주문 대사의 고아 후보: 판매자 주문 종료 시각이 [from, to)인 정산 (idx_settlement_seller_order_closed_at).
    // 종료 시각이 null인 기존 정산은 나오지 않는다
    @Query("""
            SELECT new com.justcommit.backend.settlement.application.sellerorderreconciliation.SellerOrderSettlement(
                       s.id, s.sellerOrderId, s.saleAmount, s.shippingFee, s.sellerBurdenAmount, s.sellerOrderClosedAt)
              FROM Settlement s
             WHERE s.sellerOrderClosedAt >= :from AND s.sellerOrderClosedAt < :to
             ORDER BY s.sellerOrderClosedAt, s.sellerOrderId
            """)
    List<SellerOrderSettlement> findSellerOrderSettlementsClosedBetween(@Param("from") LocalDateTime from,
                                                                        @Param("to") LocalDateTime to);

    // 판매자 주문 대사가 MISSING_SETTLEMENT를 기록하기 직전에 그사이 정산이 생긴 판매자 주문을 다시 찾는다
    @Query("SELECT s.sellerOrderId FROM Settlement s WHERE s.sellerOrderId IN :sellerOrderIds")
    List<Long> findExistingSellerOrderIds(@Param("sellerOrderIds") Collection<Long> sellerOrderIds);

    // 정산 대사가 UNREFLECTED_STATUS를 기록하기 직전에 아직 PENDING, FAILED인 정산만 다시 읽는다.
    // FOR SHARE로 잡아 기록하는 트랜잭션 동안 정산 지급이 상태를 바꾸지 못하게 한다
    // (지급 확보는 FOR UPDATE SKIP LOCKED라 이 행을 건너뛰고, 결과 반영은 커밋까지 잠깐 기다린다)
    @Query(value = """
            SELECT id
              FROM settlement
             WHERE id IN (:ids) AND status IN ('PENDING', 'FAILED')
               FOR SHARE
            """, nativeQuery = true)
    List<Long> lockUnfinishedIds(@Param("ids") Collection<Long> ids);
}
