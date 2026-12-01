package com.justcommit.backend.payment.infrastructure.repository;

import com.justcommit.backend.payment.domain.CashOut;
import com.justcommit.backend.payment.domain.CashOutStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Optional;

// 인출 건 상태 변경은 모두 PENDING일 때만 바꾸는 조건부 update. 0건이면 다른 경로가 먼저 반영한 것
public interface CashOutRepository extends JpaRepository<CashOut, Long> {

    Optional<CashOut> findByWalletIdAndIdempotencyKey(Long walletId, String idempotencyKey);

    Page<CashOut> findByWalletId(Long walletId, Pageable pageable);

    // 탈퇴 확인: 지갑에 주어진 상태의 인출 건이 하나라도 있는지 (idx_cash_out_wallet_requested_at)
    boolean existsByWalletIdAndStatusIn(Long walletId, Collection<CashOutStatus> statuses);

    // 지급 완료: PENDING일 때만 COMPLETED로
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update CashOut c
               set c.status = com.justcommit.backend.payment.domain.CashOutStatus.COMPLETED,
                   c.completedAt = :completedAt,
                   c.nextAttemptAt = null,
                   c.updatedAt = :completedAt
             where c.id = :id
               and c.status = com.justcommit.backend.payment.domain.CashOutStatus.PENDING
            """)
    int markCompleted(@Param("id") Long id, @Param("completedAt") LocalDateTime completedAt);

    // 확정 실패: PENDING일 때만 FAILED로. 호출자가 먼저 잠근 회원 지갑에 이어서 잔액을 복원하므로
    // 영속성 컨텍스트를 비우지 않는다 (clearAutomatically면 잠근 지갑 엔티티가 분리되어 복원이 저장되지 않음)
    @Modifying(flushAutomatically = true)
    @Query("""
            update CashOut c
               set c.status = com.justcommit.backend.payment.domain.CashOutStatus.FAILED,
                   c.lastError = :failureCode,
                   c.nextAttemptAt = null,
                   c.updatedAt = :now
             where c.id = :id
               and c.status = com.justcommit.backend.payment.domain.CashOutStatus.PENDING
            """)
    int markFailed(@Param("id") Long id, @Param("failureCode") String failureCode, @Param("now") LocalDateTime now);

    // 신청 직후 은행 응답이 확인 필요일 때: PENDING일 때만 REVIEW_REQUIRED로 (복구 스케줄러가 아직 확보하지 않은 건)
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update CashOut c
               set c.status = com.justcommit.backend.payment.domain.CashOutStatus.REVIEW_REQUIRED,
                   c.lastError = :reason,
                   c.nextAttemptAt = null,
                   c.updatedAt = :now
             where c.id = :id
               and c.status = com.justcommit.backend.payment.domain.CashOutStatus.PENDING
            """)
    int markReviewRequired(@Param("id") Long id, @Param("reason") String reason, @Param("now") LocalDateTime now);

    // ===== 결과 불명 복구 스케줄러 =====

    // 다음 확보 시각이 지난 PENDING 인출 한 건을 잠근다. 여러 인스턴스가 같은 건을 집지 않게 SKIP LOCKED.
    // 부분 인덱스 idx_cash_out_recovery_due를 탄다
    @Query(value = """
            select id from cash_out
            where status = 'PENDING' and next_attempt_at <= :now
            order by next_attempt_at, id
            limit 1
            for update skip locked
            """, nativeQuery = true)
    Optional<Long> lockNextRecoveryTarget(@Param("now") LocalDateTime now);

    // 확보한 건에 횟수 +1과 임대를 건다: 커밋 뒤 잠금이 풀려도 임대가 끝날 때까지 다른 인스턴스의 대상이 아니다
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update CashOut c
               set c.attemptCount = c.attemptCount + 1, c.nextAttemptAt = :leasedUntil, c.updatedAt = :now
             where c.id = :id
            """)
    int leaseRecovery(@Param("id") Long id, @Param("leasedUntil") LocalDateTime leasedUntil,
                      @Param("now") LocalDateTime now);

    @Query("""
            select new com.justcommit.backend.payment.infrastructure.repository.CashOutRecoveryTarget(
                c.id, c.amount, c.bankCode, c.accountNoEnc, c.accountHolder, c.requestedAt,
                c.attemptCount, c.nextAttemptAt)
            from CashOut c
            where c.id = :id
            """)
    Optional<CashOutRecoveryTarget> findRecoveryTarget(@Param("id") Long id);

    // 아직 이 확보의 처리권이 있는지: PENDING이고, 확보할 때의 횟수와 임대 값이 그대로
    @Query("""
            select count(c) > 0 from CashOut c
            where c.id = :id
              and c.status = com.justcommit.backend.payment.domain.CashOutStatus.PENDING
              and c.attemptCount = :attemptCount
              and c.nextAttemptAt = :leasedUntil
            """)
    boolean holdsLease(@Param("id") Long id, @Param("attemptCount") int attemptCount,
                       @Param("leasedUntil") LocalDateTime leasedUntil);

    // 결과 불명 보류: 처리권이 있을 때만 횟수와 다음 확보 시각을 바꾼다.
    // 임대가 끝나 다른 인스턴스가 다시 잡았거나 다른 경로가 먼저 확정했으면 0건 (이전 작업자의 늦은 반영 방지)
    // attemptCount: 반영할 횟수. 은행 401은 횟수에 넣지 않으려고 확보 때 올린 1을 되돌린 값을 넣는다
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update CashOut c
               set c.attemptCount = :attemptCount, c.nextAttemptAt = :nextAttemptAt, c.lastError = :reason,
                   c.updatedAt = :now
             where c.id = :id
               and c.status = com.justcommit.backend.payment.domain.CashOutStatus.PENDING
               and c.attemptCount = :expectedAttemptCount
               and c.nextAttemptAt = :leasedUntil
            """)
    int deferRecovery(@Param("id") Long id,
                      @Param("expectedAttemptCount") int expectedAttemptCount,
                      @Param("leasedUntil") LocalDateTime leasedUntil,
                      @Param("attemptCount") int attemptCount,
                      @Param("nextAttemptAt") LocalDateTime nextAttemptAt,
                      @Param("reason") String reason,
                      @Param("now") LocalDateTime now);

    // 신청 직후 지급이 은행 401: PENDING 유지, 사유를 남기고 다음 확보를 미룬다.
    // 복구 스케줄러가 아직 확보하지 않았을 때만 (attempt_count = 0)
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update CashOut c
               set c.nextAttemptAt = :nextAttemptAt, c.lastError = :reason, c.updatedAt = :now
             where c.id = :id
               and c.status = com.justcommit.backend.payment.domain.CashOutStatus.PENDING
               and c.attemptCount = 0
            """)
    int deferAfterAuthErrorOnRequest(@Param("id") Long id,
                                     @Param("nextAttemptAt") LocalDateTime nextAttemptAt,
                                     @Param("reason") String reason,
                                     @Param("now") LocalDateTime now);

    // 복구 스케줄러의 REVIEW_REQUIRED: 조건은 deferRecovery와 같다
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update CashOut c
               set c.status = com.justcommit.backend.payment.domain.CashOutStatus.REVIEW_REQUIRED,
                   c.lastError = :reason,
                   c.nextAttemptAt = null,
                   c.updatedAt = :now
             where c.id = :id
               and c.status = com.justcommit.backend.payment.domain.CashOutStatus.PENDING
               and c.attemptCount = :attemptCount
               and c.nextAttemptAt = :leasedUntil
            """)
    int markReviewRequiredByRecovery(@Param("id") Long id,
                                     @Param("attemptCount") int attemptCount,
                                     @Param("leasedUntil") LocalDateTime leasedUntil,
                                     @Param("reason") String reason,
                                     @Param("now") LocalDateTime now);

    // ===== 지표 =====

    long countByStatus(CashOutStatus status);

    @Query("""
            select min(c.requestedAt) from CashOut c
            where c.status = com.justcommit.backend.payment.domain.CashOutStatus.PENDING
            """)
    Optional<LocalDateTime> findOldestPendingRequestedAt();
}
