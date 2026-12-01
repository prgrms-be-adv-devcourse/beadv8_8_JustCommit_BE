package com.justcommit.backend.payment.infrastructure.repository;

import com.justcommit.backend.payment.domain.Wallet;
import com.justcommit.backend.payment.domain.WalletType;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

public interface WalletRepository extends JpaRepository<Wallet, Long> {
    Optional<Wallet> findByMemberId(Long memberId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select w from Wallet w where w.memberId = :memberId")
    Optional<Wallet> findByMemberIdForUpdate(@Param("memberId") Long memberId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select w from Wallet w where w.id = :id")
    Optional<Wallet> findByIdForUpdate(@Param("id") Long id);

    // 시스템 지갑(HOLDING · REVENUE)만 조회한다. MEMBER는 여러 개라 쓰지 않는다
    Optional<Wallet> findByWalletType(WalletType walletType);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select w from Wallet w where w.walletType = :walletType")
    Optional<Wallet> findByWalletTypeForUpdate(@Param("walletType") WalletType walletType);

    // 가입 이벤트(MemberCreated)로 회원 지갑을 만든다. 이미 있으면 그대로 (member_id UK).
    // 필요한 시점에 만드는 기존 경로(WalletService.createIfAbsent)와 동시에 와도 지갑은 하나
    @Modifying
    @Query(value = """
            insert into wallet (wallet_type, member_id, balance, receivable, version, created_at, updated_at)
            values ('MEMBER', :memberId, 0, 0, 0, localtimestamp, localtimestamp)
            on conflict (member_id) do nothing
            """, nativeQuery = true)
    int insertMemberWalletIfAbsent(@Param("memberId") Long memberId);
}
