package com.justcommit.backend.member.member.application;

import com.justcommit.backend.common.exception.BusinessException;
import com.justcommit.backend.common.messaging.outbox.OutboxPublisher;
import com.justcommit.backend.member.address.domain.Address;
import com.justcommit.backend.member.address.infrastructure.AddressRepository;
import com.justcommit.backend.member.auth.domain.EmailPurpose;
import com.justcommit.backend.member.auth.infrastructure.redis.EmailVerificationRedisStore;
import com.justcommit.backend.member.domain.Member;
import com.justcommit.backend.member.domain.MemberEmail;
import com.justcommit.backend.member.domain.exception.MemberErrorCode;
import com.justcommit.backend.member.event.MemberCreated;
import com.justcommit.backend.member.infrastructure.crypto.AccountCipher;
import com.justcommit.backend.member.infrastructure.crypto.MemberHmac;
import com.justcommit.backend.member.infrastructure.repository.MemberRepository;
import com.justcommit.backend.member.infrastructure.repository.MemberUniqueConstraints;
import com.justcommit.backend.member.withdrawal.application.RejoinRestriction;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static com.justcommit.backend.member.infrastructure.repository.MemberUniqueConstraints.isViolated;

// 회원가입·닉네임·휴대폰 중복 확인
@Service
@RequiredArgsConstructor
public class SignupService {
  private final MemberRepository memberRepository;
  private final AddressRepository addressRepository;
  private final EmailVerificationRedisStore verificationStore;
  private final PasswordEncoder passwordEncoder;
  private final AccountCipher accountCipher;
  private final MemberHmac memberHmac;
  private final RejoinRestriction rejoinRestriction;
  private final OutboxPublisher outboxPublisher;

  // 회원가입: 이메일 인증 확인 → 중복 검사 → 회원 저장 → 기본 배송지 저장
  // 인증 완료 기록(Redis)은 가입 후에도 지우지 않는다 (#720). 지우면 커밋이 실패했을 때 가입은 롤백되는데 인증만 사라진다.
  // 남겨 둬도 가입된 이메일은 중복 검사 · UNIQUE가 막고, 기록은 TTL(30분)이 지나면 사라진다
  @Transactional
  public SignupResult signup(SignupCommand command) {
    String email = MemberEmail.normalize(command.email());

    // 인증 없이 가입 API 직접 호출해도 여기서 막힘
    if (!verificationStore.isVerified(EmailPurpose.SIGNUP, email)) {
      throw new BusinessException(MemberErrorCode.EMAIL_NOT_VERIFIED);
    }

    // 1. 먼저 조회해서 어떤 값이 겹쳤는지 알려 줌
    if (memberRepository.existsByEmail(email)) {
      throw new BusinessException(MemberErrorCode.DUPLICATE_EMAIL);
    }
    if (memberRepository.existsByNickname(command.nickname())) {
      throw new BusinessException(MemberErrorCode.DUPLICATE_NICKNAME);
    }
    if (memberRepository.existsByPhone(command.phone())) {
      throw new BusinessException(MemberErrorCode.DUPLICATE_PHONE);
    }
    String accountHash = memberHmac.accountHash(command.bankCode(), command.accountNo());
    if (memberRepository.existsByAccountHash(accountHash)) {
      throw new BusinessException(MemberErrorCode.DUPLICATE_ACCOUNT);
    }

    Member member = Member.createLocal(
            email,
            passwordEncoder.encode(command.password()),
            command.nickname(),
            command.phone(),
            command.bankCode(),
            accountCipher.encrypt(command.accountNo()),
            accountHash,
            command.accountHolder()
    );

    // 2. 동시 가입으로 위 검사를 둘 다 통과한 경우 DB UNIQUE 제약이 막음 -> 409로 변환
    try {
      memberRepository.saveAndFlush(member);
    } catch (DataIntegrityViolationException e) {
      throw new BusinessException(toDuplicateErrorCode(e));
    }

    // 30일 안에 탈퇴한 이메일 · 휴대폰이면 가입 전체를 롤백 (#407). 회원을 INSERT한 뒤, 커밋 전에 확인
    rejoinRestriction.check(email, command.phone());

    // 3. 가입 시 입력한 배송지를 기본 배송지로 저장(기본 배송지 1개)
    addressRepository.save(Address.createDefault(
            member,
            command.recipientName(),
            command.recipientPhone(),
            command.zipcode(),
            command.address1(),
            command.address2(),
            command.addressName()
    ));

    // 4. 다른 서비스에 가입을 알림 (같은 트랜잭션에 저장, 커밋된 뒤에만 발행). 가입 직후는 판매자가 아님
    outboxPublisher.publish(MemberCreated.from(member, false));

    return new SignupResult(member.getId(), member.getNickname());
  }

  // 닉네임 사용 가능 여부 (중복 확인 API)
  @Transactional(readOnly = true)
  public boolean isNicknameAvailable(String nickname) {
    return !memberRepository.existsByNickname(nickname);
  }

  // 핸드폰 번호 사용 가능 여부 (중복 확인 API)
  // 가입된 번호면 false, 30일 안에 탈퇴한 번호면 409 REJOIN_RESTRICTED_PHONE으로 이유를 알려 줌 (#611)
  @Transactional(readOnly = true)
  public boolean isPhoneAvailable(String phone) {
    if (memberRepository.existsByPhone(phone)) {
      return false;
    }
    rejoinRestriction.checkPhone(phone);
    return true;
  }

  // DB가 알려 준 제약 이름으로 어떤 값이 겹쳤는지 구분
  private MemberErrorCode toDuplicateErrorCode(DataIntegrityViolationException e) {
    if (isViolated(e, MemberUniqueConstraints.EMAIL)) {
      return MemberErrorCode.DUPLICATE_EMAIL;
    }
    if (isViolated(e, MemberUniqueConstraints.NICKNAME)) {
      return MemberErrorCode.DUPLICATE_NICKNAME;
    }
    if (isViolated(e, MemberUniqueConstraints.PHONE)) {
      return MemberErrorCode.DUPLICATE_PHONE;
    }
    if (isViolated(e, MemberUniqueConstraints.ACCOUNT_HASH)) {
      return MemberErrorCode.DUPLICATE_ACCOUNT;
    }
    throw e;  // 예상하지 못한 제약 위반은 숨기지 않고 그대로 던짐 (500 + 로그)
  }
}
