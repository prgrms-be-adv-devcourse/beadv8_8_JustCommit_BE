package com.justcommit.backend.product.product.infrastructure;

import com.justcommit.backend.product.ProductStatus;
import com.justcommit.backend.product.product.domain.Product;
import com.justcommit.backend.product.product.event.ProductEventSource;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Limit;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.jpa.repository.*;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

// 규칙: 상품 행을 바꾸는 일괄 UPDATE 쿼리는 반드시 p.version = p.version + 1을 함께 넣는다 (@PreUpdate는 일괄 UPDATE에서 돌지 않음, ADR 0021)
public interface ProductRepository extends JpaRepository<Product, Long>, JpaSpecificationExecutor<Product> {

    // 판매 중이고 숨김이 아닌 상품만 이 주문으로 예약
    // 반환값 = 바뀐 행 수. productIds 개를 요청했는데. 그것과 다른 개수의 행이 바뀌었다면 품목 중 몇가지는 구매 불가 -> 예외
    // 동시성 : 주문 여러개가 동시에 잡으려고 할 경우, DB가 행 단위로 줄을 세워서 먼저 온쪽을 바꿈 -> 한 주문만 성공함
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE Product p
            SET p.status = com.justcommit.backend.product.ProductStatus.PAYMENT_PENDING,
                p.reservedOrderId = :orderId,
                p.version = p.version + 1,
                p.updatedAt = CURRENT_TIMESTAMP
            WHERE p.id IN :productIds
              AND p.status = com.justcommit.backend.product.ProductStatus.ACTIVE
              AND p.hidden = false
              AND p.adminHidden = false
            """)
    int reserve(@Param("orderId") Long orderId, @Param("productIds") List<Long> productIds);

    // 검수 결과 반영: 검수 버전이 같고 기대한 상태일 때만 바꿈 (그사이 수정 · 삭제 · 예약됐으면 0건 → 반영 안 함)
    // 같은 트랜잭션에서 검수 기록(ImageReview)을 계속 고치므로 영속성 컨텍스트를 비우지 않음
    @Modifying(flushAutomatically = true)
    @Query("""
            UPDATE Product p
            SET p.status = :to,
                p.version = p.version + 1,
                p.updatedAt = CURRENT_TIMESTAMP
            WHERE p.id = :productId
              AND p.reviewVersion = :reviewVersion
              AND p.status = :from
            """)
    int applyReviewResult(@Param("productId") Long productId, @Param("reviewVersion") int reviewVersion,
                          @Param("from") ProductStatus from, @Param("to") ProductStatus to);

    // 이 주문이 예약한 상품만 판매 중으로 되돌림. 판매자가 탈퇴했으면 DELETED (product.md 「판매자 탈퇴」)
    // 탈퇴 처리와 동시에 실행돼도 맞도록 lockByReservedOrder로 행을 먼저 잠근 뒤 부른다
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE Product p
            SET p.status = CASE
                    WHEN EXISTS (SELECT 1 FROM MemberReplica m
                                 WHERE m.memberId = p.sellerId AND m.withdrawn = true)
                    THEN com.justcommit.backend.product.ProductStatus.DELETED
                    ELSE com.justcommit.backend.product.ProductStatus.ACTIVE
                END,
                p.reservedOrderId = null,
                p.version = p.version + 1,
                p.updatedAt = CURRENT_TIMESTAMP
            WHERE p.reservedOrderId = :orderId
              AND p.status = com.justcommit.backend.product.ProductStatus.PAYMENT_PENDING
            """)
    int release(@Param("orderId") Long orderId);

    // 이 주문이 예약한 상품만 판매 완료로
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE Product p
            SET p.status = com.justcommit.backend.product.ProductStatus.SOLD_OUT,
                p.version = p.version + 1,
                p.updatedAt = CURRENT_TIMESTAMP
            WHERE p.reservedOrderId = :orderId
              AND p.status = com.justcommit.backend.product.ProductStatus.PAYMENT_PENDING
            """)
    int markSoldOut(@Param("orderId") Long orderId);

    // 판매 재개: 이 주문이 잡은 상품 한 건만 판매 중으로 되돌림 (결제 후 취소 · 반품, 취소가 판매 완료보다 먼저 와도 맞게)
    // hide = true면 숨김도 켬 (판매자 거절 · 자동 거절 · 반품). false면 숨김 상태를 그대로 둠
    // 이미 다른 주문에 다시 팔린 상품은 reservedOrderId가 달라 건드리지 않음
    // 판매자가 탈퇴했으면 DELETED (product.md 「판매자 탈퇴」). lockById로 행을 먼저 잠근 뒤 부른다
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE Product p
            SET p.status = CASE
                    WHEN EXISTS (SELECT 1 FROM MemberReplica m
                                 WHERE m.memberId = p.sellerId AND m.withdrawn = true)
                    THEN com.justcommit.backend.product.ProductStatus.DELETED
                    ELSE com.justcommit.backend.product.ProductStatus.ACTIVE
                END,
                p.reservedOrderId = null,
                p.hidden = CASE WHEN :hide = true THEN true ELSE p.hidden END,
                p.version = p.version + 1,
                p.updatedAt = CURRENT_TIMESTAMP
            WHERE p.id = :productId
              AND p.reservedOrderId = :orderId
              AND p.status IN (com.justcommit.backend.product.ProductStatus.PAYMENT_PENDING,
                               com.justcommit.backend.product.ProductStatus.SOLD_OUT)
            """)
    int releaseItem(@Param("productId") Long productId, @Param("orderId") Long orderId, @Param("hide") boolean hide);

    // 판매자 탈퇴: 판매 중(숨김 포함) · 검수 중 · 반려 상품을 소프트 삭제. 결제 대기 · 판매 완료 상품은 주문 기록 때문에 남김
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE Product p
            SET p.status = com.justcommit.backend.product.ProductStatus.DELETED,
                p.version = p.version + 1,
                p.updatedAt = CURRENT_TIMESTAMP
            WHERE p.sellerId = :sellerId
              AND p.status IN (com.justcommit.backend.product.ProductStatus.ACTIVE,
                               com.justcommit.backend.product.ProductStatus.REVIEW_PENDING,
                               com.justcommit.backend.product.ProductStatus.REJECTED)
            """)
    int deleteOnSaleBySeller(@Param("sellerId") Long sellerId);

    // ── 판매자 탈퇴와 예약 해제의 순서 맞추기 ───────────────────────
    // 커밋 전 변경은 서로 보이지 않아, 잠금 없이 동시에 실행되면 탈퇴한 판매자의 상품이 ACTIVE로 남을 수 있다.
    // 두 쪽 모두 상품 행을 먼저 잠그고 다음 문장에서 바꾸면, 뒤에 온 쪽이 앞 쪽의 커밋을 기다렸다가 커밋된 값을 보고 판단한다.
    // 잠그는 순서를 id 순으로 같게 해 서로 기다리다 멈추지(데드락) 않게 한다

    // 예약 해제 전: 이 주문이 잡은 상품 행을 잠금
    @Query(value = "SELECT id FROM product WHERE reserved_order_id = :orderId ORDER BY id FOR UPDATE",
            nativeQuery = true)
    List<Long> lockByReservedOrder(@Param("orderId") Long orderId);

    // 판매 재개 전: 이 상품 행을 잠금
    @Query(value = "SELECT id FROM product WHERE id = :productId FOR UPDATE", nativeQuery = true)
    List<Long> lockById(@Param("productId") Long productId);

    // 판매자 탈퇴 전: 그 판매자의 상품 중 나중에 판매 중으로 되돌아올 수 있는 행을 잠금
    @Query(value = """
            SELECT id FROM product
            WHERE seller_id = :sellerId AND status IN ('REVIEW_PENDING', 'REJECTED', 'ACTIVE', 'PAYMENT_PENDING', 'SOLD_OUT')
            ORDER BY id FOR UPDATE
            """, nativeQuery = true)
    List<Long> lockChangeableBySeller(@Param("sellerId") Long sellerId);

    // 목록: 품종을 함께 조회해 N+1 방지 (사진은 Product의 @BatchSize로 처리)
    @Override
    @EntityGraph(attributePaths = "species") //상품 조회시 품종을 함께 Join 으로 가져옴
    Page<Product> findAll(Specification<Product> spec, Pageable pageable);

    // 상세: 품종과 사진을 함께 조회
    @EntityGraph(attributePaths = {"species", "images"})
    Optional<Product> findWithDetailById(Long id);

    // 같은 orderId로 다시 온 예약인지 확인: 이 주문이 잡고 있는 결제 대기 상품 수
    long countByReservedOrderIdAndStatusAndIdIn(Long reservedOrderId, ProductStatus status, Collection<Long> ids);

    // 상품 이벤트 payload (ADR 0021 · 0030, 대표 사진은 sortOrder 0): 엔티티가 아니라 DB 값을 바로 읽어, 같은 트랜잭션의 일괄 UPDATE · 엔티티 수정 뒤 새 값이 나옴
    @Query("""
            SELECT new com.justcommit.backend.product.product.event.ProductEventSource(
                p.id, p.species.id, p.sellerId, p.status,
                CASE WHEN p.hidden = true OR p.adminHidden = true THEN true ELSE false END, p.version,
                p.title, p.price,
                (SELECT i.s3Url FROM ProductImage i WHERE i.product = p AND i.sortOrder = 0),
                p.description, p.growNote, p.heightCm, p.potSize)
            FROM Product p
            WHERE p.id IN :ids
            ORDER BY p.id
            """)
    List<ProductEventSource> findEventSources(@Param("ids") Collection<Long> ids);

    // 다른 모듈용 다건 조회: 품종을 함께 조회해 N+1 방지
    @EntityGraph(attributePaths = "species")
    List<Product> findWithSpeciesByIdIn(List<Long> ids);

    // 검색 색인: 상품 하나를 품종과 함께 (#485)
    @EntityGraph(attributePaths = "species")
    Optional<Product> findWithSpeciesById(Long id);

    // 전체 색인: id 순서로 limit개씩 (키셋 페이지, 삭제 상품 포함). OFFSET과 달리 뒤로 갈수록 느려지지 않음
    @EntityGraph(attributePaths = "species")
    List<Product> findByIdGreaterThanOrderByIdAsc(Long id, Limit limit);

    // 검색 정합성 점검(#637): 이 중 DB에 행이 있는 상품 id (인덱스에만 남은 문서를 찾으려고)
    @Query("SELECT p.id FROM Product p WHERE p.id IN :ids")
    List<Long> findExistingIds(@Param("ids") Collection<Long> ids);

    @Lock(LockModeType.PESSIMISTIC_WRITE) // 커밋 전까지 이 상품 행을 잠가 주문 예약(reserve)과 동시에 실행돼도 덮어쓰지 않게 함
    Optional<Product> findWithLockById(@Param("id") Long id);

    //상태별 개수 조회 결과
    interface StatusCount{
        ProductStatus getStatus();
        Long getCount();
    }

    // 등록 제한: 검수 중인 상품 수
    long countBySellerIdAndStatus(Long sellerId, ProductStatus status);

    // 등록 제한: 오늘 등록한 상품 수 (삭제 포함이라 상태 조건 없음)
    long countBySellerIdAndCreatedAtGreaterThanEqual(Long sellerId, LocalDateTime from);

    // 판매자의 상품 상태별로 count ( 삭제 제외, hidden=null 로 들어오면 숨김 여부로 필터링 하지 않음)
    // 숨김은 sellerCondition 과 같이 판매자 숨김 또는 관리자 강제 숨김
    @Query("""
            SELECT p.status AS status, COUNT(p) AS count
            FROM Product p
            WHERE p.sellerId = :sellerId
              AND p.status <> com.justcommit.backend.product.ProductStatus.DELETED
              AND (:hidden IS NULL
                   OR (CASE WHEN p.hidden = true OR p.adminHidden = true THEN true ELSE false END) = :hidden)
            GROUP BY p.status
            """)
    List<StatusCount> countByStatus(@Param("sellerId") Long sellerId, @Param("hidden") Boolean hidden);
}
