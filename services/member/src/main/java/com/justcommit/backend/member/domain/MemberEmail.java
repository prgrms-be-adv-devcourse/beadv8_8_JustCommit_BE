package com.justcommit.backend.member.domain;

import java.util.Locale;

// 회원 이메일 규칙. 가입 · 로그인 · 이메일 인증 · HMAC이 모두 이 값으로 저장 · 비교한다
// (Redis 키 · DB 값 · 해시가 서로 일치해야 하므로 한 곳에서만 정한다)
public final class MemberEmail {

  private MemberEmail() {
  }

  // 앞뒤 공백을 빼고 소문자로
  public static String normalize(String email) {
    return email.trim().toLowerCase(Locale.ROOT);
  }
}
