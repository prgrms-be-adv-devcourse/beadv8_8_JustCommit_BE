package com.justcommit.backend.member.infrastructure.repository;

import org.springframework.dao.DataIntegrityViolationException;

// member 테이블 UNIQUE 제약 이름 (Member 엔티티의 @UniqueConstraint와 같은 값)
// 동시 요청이 조회 검사를 함께 통과해 DB 제약에 걸렸을 때, 어떤 값이 겹쳤는지 구분하는 데 쓴다
public final class MemberUniqueConstraints {

  public static final String EMAIL = "uk_member_email";
  public static final String NICKNAME = "uk_member_nickname";
  public static final String PHONE = "uk_member_phone";
  public static final String PROVIDER = "uk_member_provider";
  public static final String ACCOUNT_HASH = "uk_member_account_hash";

  private MemberUniqueConstraints() {
  }

  // DB가 알려 준 오류 메시지에 이 제약 이름이 있는지
  public static boolean isViolated(DataIntegrityViolationException e, String constraintName) {
    return String.valueOf(e.getMostSpecificCause().getMessage()).contains(constraintName);
  }
}
