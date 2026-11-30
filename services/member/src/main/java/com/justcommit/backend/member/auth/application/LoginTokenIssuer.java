package com.justcommit.backend.member.auth.application;

import com.justcommit.backend.member.auth.infrastructure.jwt.JwtProvider;
import com.justcommit.backend.member.domain.Member;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

// 로그인 결과 발급 (이메일 로그인 · 소셜 로그인 · 소셜 가입 직후 로그인 공통): Access 발급 → Refresh 발급 · Redis 저장
// 회원 잠금 · 상태 확인 · 발급 시각(issuedAt) 결정은 호출하는 쪽이 끝낸 뒤 부른다 (#409, #546)
@Component
public class LoginTokenIssuer {

  private final JwtProvider jwtProvider;
  private final RefreshTokenIssuer refreshTokenIssuer;
  // Access 토큰 유효 시간 (application.yml의 jwt.access-token-expiration: 30m → Duration으로 자동 변환)
  private final Duration accessTokenExpiration;

  public LoginTokenIssuer(JwtProvider jwtProvider, RefreshTokenIssuer refreshTokenIssuer,
                          @Value("${jwt.access-token-expiration}") Duration accessTokenExpiration) {
    this.jwtProvider = jwtProvider;
    this.refreshTokenIssuer = refreshTokenIssuer;
    this.accessTokenExpiration = accessTokenExpiration;
  }

  public LoginResult issue(Member member, Instant issuedAt) {
    String role = member.getRole().name();
    String accessToken = jwtProvider.createAccessToken(member.getId(), role, issuedAt);
    String refreshToken = refreshTokenIssuer.issue(member.getId(), member.getTokenVersion());

    return new LoginResult(
            member.getId(),
            accessToken,
            accessTokenExpiration.toSeconds(),
            member.getNickname(),
            role,
            refreshToken,
            RefreshTokenIssuer.REFRESH_TOKEN_TTL
    );
  }
}
