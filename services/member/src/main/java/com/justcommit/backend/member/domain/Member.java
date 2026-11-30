package com.justcommit.backend.member.domain;

import com.justcommit.backend.common.entity.BaseTimeEntity;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

// 회원 (id, created_at, updated_at은 BaseTimeEntity에서 상속)
@Entity
@Table(
        name = "member",
        uniqueConstraints = {
                // 제약 이름을 직접 지정 -> 중복 저장 시 어떤 값이 겹쳤는지 구분 가능
                @UniqueConstraint(name = "uk_member_email", columnNames = "email"),
                @UniqueConstraint(name = "uk_member_nickname", columnNames = "nickname"),
                @UniqueConstraint(name = "uk_member_phone", columnNames = "phone"),
                @UniqueConstraint(name = "uk_member_provider", columnNames = {"provider", "provider_id"}),
                @UniqueConstraint(name = "uk_member_account_hash", columnNames = "account_hash")
        }
)
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class Member extends BaseTimeEntity  {
        @Column(length = 100)
        private String email; // 카카오 회원은 카카오가 인증한 이메일 저장

        @Column(length = 100)
        private String password; // BCrypt 해시(60자), 소셜 회원은 NULL

        @Column(length = 20)
        private String nickname;

        @Column(length = 20)
        private String phone; // 숫자만 저장

        @Enumerated(EnumType.STRING)
        @Column(nullable = false, length = 20)
        private Role role;

        @Enumerated(EnumType.STRING)
        @Column(nullable = false, length = 20)
        private Provider provider;

        @Column(name = "provider_id", length = 100)
        private String providerId; // 소셜 회원 식별값, 로컬 회원은 NULL

        // 계좌 (구매자 예치금 충전·환급, 판매자 정산에 공통 사용) — 가입 시 필수
        @Column(name = "bank_code", length = 10)
        private String bankCode;

        @Column(name = "account_no_enc", length = 255)
        private String accountNoEnc; // AES-256-GCM 암호문 ("v1:" + Base64)

        @Column(name = "account_hash", length = 64)
        private String accountHash; // 계좌 중복 확인용 HMAC (MemberHmac.accountHash, hex 64글자). 기존 회원은 NULL

        @Column(name = "account_holder", length = 50) // 예금주
        private String accountHolder;

        @Column(name = "account_updated_at")
        private LocalDateTime accountUpdatedAt;

        @Enumerated(EnumType.STRING)
        @Column(nullable = false, length = 20)
        private MemberStatus status;

        // 인증 버전 (#409): 비밀번호 변경 · 탈퇴 때 1 올려, 그 전에 발급한 Refresh를 재발급할 수 없게 한다
        // JPA @Version은 인증 폐기와 무관한 회원 정보 변경에도 증가하므로 쓰지 않는다
        @Column(name = "token_version", nullable = false)
        private int tokenVersion;

        // 이메일·비밀번호 회원가입 (권한 MEMBER, 상태 ACTIVE로 고정)
        public static Member createLocal(String email, String encodedPassword, String nickname, String phone,
                                         String bankCode, String encryptedAccountNo, String accountHash, String accountHolder) {
                return newActiveMember(Provider.LOCAL, null, email, encodedPassword, nickname, phone,
                        bankCode, encryptedAccountNo, accountHash, accountHolder);
        }

        // 소셜 회원가입 (비밀번호 없음, 권한 MEMBER, 상태 ACTIVE로 고정)
        // email·provider·providerId는 가입 토큰에서 꺼낸 값 (카카오가 인증한 정보)
        public static Member createSocial(Provider provider, String providerId, String email,
                                          String nickname, String phone,
                                          String bankCode, String encryptedAccountNo, String accountHash, String accountHolder) {
                if (provider == Provider.LOCAL) {
                        throw new IllegalArgumentException("소셜 회원은 소셜 가입 경로로만 생성할 수 있습니다.");
                }
                return newActiveMember(provider, providerId, email, null, nickname, phone,
                        bankCode, encryptedAccountNo, accountHash, accountHolder);
        }

        // 가입 공통: 권한 MEMBER, 상태 ACTIVE, 계좌 등록 시각 = 지금
        private static Member newActiveMember(Provider provider, String providerId, String email, String encodedPassword,
                                              String nickname, String phone,
                                              String bankCode, String encryptedAccountNo, String accountHash, String accountHolder) {
                Member member = new Member();
                member.email = email;
                member.password = encodedPassword;
                member.nickname = nickname;
                member.phone = phone;
                member.role = Role.MEMBER;
                member.provider = provider;
                member.providerId = providerId;
                member.status = MemberStatus.ACTIVE;
                member.bankCode = bankCode;
                member.accountNoEnc = encryptedAccountNo;
                member.accountHash = accountHash;
                member.accountHolder = accountHolder;
                member.accountUpdatedAt = LocalDateTime.now();
                return member;
        }

        // 판매자 등록 시 권한 변경
        public void promoteToSeller() {
                if (this.role == Role.MEMBER) {
                        this.role = Role.SELLER;
                }
        }

        // 닉네임 변경 (형식은 요청 검증, 중복은 서비스 확인 + DB UNIQUE 제약이 맡음)
        public void changeNickname(String nickname) {
          this.nickname = nickname;
        }

        // 비밀번호 변경 (BCrypt 해시를 받음. 현재 비밀번호 확인은 서비스가 맡음)
        public void changePassword(String encodedPassword) {
          this.password = encodedPassword;
        }

        // 환급 계좌 변경 (#413): 계좌 값 네 개를 함께 바꾼다 (암호화 · HMAC · 중복 확인은 서비스가 맡음)
        public void changeAccount(String bankCode, String encryptedAccountNo, String accountHash, String accountHolder) {
          this.bankCode = bankCode;
          this.accountNoEnc = encryptedAccountNo;
          this.accountHash = accountHash;
          this.accountHolder = accountHolder;
          this.accountUpdatedAt = LocalDateTime.now();
        }

        // 인증 버전을 1 올린다 (비밀번호 변경 · 탈퇴). DB 값만 바꾸며, 기존 Access 폐기 기록은 별도 처리한다
        // 올리기만 한다: 되돌리면 무효화된 Refresh를 다시 쓸 수 있게 된다
        public void increaseTokenVersion() {
          this.tokenVersion++;
        }

        // 탈퇴 (#407): 개인정보 · 계좌를 지우고 DELETED로. 가입 방식(provider) · 역할은 남긴다 (docs 「익명화」)
        // 인증 버전은 토큰 폐기(revoke)가 올린다
        public void withdraw() {
          this.email = null;
          this.password = null;
          this.nickname = null;
          this.phone = null;
          this.providerId = null;
          this.bankCode = null;
          this.accountNoEnc = null;
          this.accountHash = null;
          this.accountHolder = null;
          this.accountUpdatedAt = null;
          this.status = MemberStatus.DELETED;
        }

        // 카카오 연결 해제 (#422): ACTIVE에서만 INACTIVE로. 인증 버전은 토큰 폐기(revoke)가 올린다
        public void markSocialUnlinked() {
          if (this.status != MemberStatus.ACTIVE) {
            throw new IllegalStateException("ACTIVE 회원만 연결 해제 상태로 바꿀 수 있습니다: " + this.status);
          }
          this.status = MemberStatus.INACTIVE;
        }

        // 카카오 재로그인 복구 (#422): INACTIVE에서만 ACTIVE로
        public void restoreActive() {
          if (this.status != MemberStatus.INACTIVE) {
            throw new IllegalStateException("INACTIVE 회원만 복구할 수 있습니다: " + this.status);
          }
          this.status = MemberStatus.ACTIVE;
        }
}
