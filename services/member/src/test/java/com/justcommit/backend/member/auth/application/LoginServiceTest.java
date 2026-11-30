package com.justcommit.backend.member.auth.application;

import com.justcommit.backend.common.exception.BusinessException;
import com.justcommit.backend.member.auth.infrastructure.jwt.JwtProvider;
import com.justcommit.backend.member.domain.Member;
import com.justcommit.backend.member.domain.MemberStatus;
import com.justcommit.backend.member.domain.exception.MemberErrorCode;
import com.justcommit.backend.member.infrastructure.lock.MemberLocker;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;

@ExtendWith(MockitoExtension.class)
class LoginServiceTest {

  @Mock
  private MemberLocker memberLocker;

  @Mock
  private PasswordEncoder passwordEncoder;

  @Mock
  private JwtProvider jwtProvider;

  @Mock
  private RefreshTokenIssuer refreshTokenIssuer;

  @Mock
  private AccessIssueTimeGuard accessIssueTimeGuard;

  private LoginService loginService;

  private static final String EMAIL = "test@gmail.com";
  private static final String PASSWORD = "plant1234";
  private static final String ENCODED_PASSWORD = "encoded-password";
  private static final Long MEMBER_ID = 1L;
  private static final Instant NOW = Instant.parse("2026-11-14T01:00:00Z");

  // @Value 필드는 Spring없이 채워지지 않아서 직접 주입
  @BeforeEach
  void setUp() {
    // 토큰 발급은 실제 LoginTokenIssuer에 위 mock(JwtProvider · RefreshTokenIssuer)을 넣어 같이 확인
    LoginTokenIssuer loginTokenIssuer = new LoginTokenIssuer(jwtProvider, refreshTokenIssuer, Duration.ofMinutes(30));
    loginService = new LoginService(memberLocker, passwordEncoder, loginTokenIssuer, accessIssueTimeGuard);
    // 가드는 넘겨받은 로그인 처리를 그대로 한 번 실행 (트랜잭션 · 대기는 AccessIssueTimeGuardIntegrationTest에서 확인)
    lenient().when(accessIssueTimeGuard.runWithRetry(any()))
        .thenAnswer(invocation -> invocation.<Supplier<?>>getArgument(0).get());
  }

  private Member member() {
    Member member = Member.createLocal(EMAIL, ENCODED_PASSWORD, "떡볶이", "01012345678",
            "004", "v1:encrypted-account", null, "홍길동");
    ReflectionTestUtils.setField(member, "id", MEMBER_ID);
    return member;
  }

  @Test
  @DisplayName("로그인 성공: 정규화한 이메일로 조회하고 Access토큰과 Refresh토큰을 발급")
  void login_success() {
    given(memberLocker.lockByEmail(EMAIL)).willReturn(Optional.of(member()));
    given(passwordEncoder.matches(PASSWORD, ENCODED_PASSWORD)).willReturn(true);
    given(accessIssueTimeGuard.issuableNow(MEMBER_ID)).willReturn(NOW);
    given(jwtProvider.createAccessToken(MEMBER_ID, "MEMBER", NOW)).willReturn("access-token");
    given(refreshTokenIssuer.issue(MEMBER_ID, 0)).willReturn("refresh-token");

    // when: 앞뒤 공백·대문자가 섞인 이메일로 요청
    LoginResult result = loginService.login(new LoginCommand("  Test@Gmail.com ", PASSWORD));

    // then: 응답 값
    assertThat(result.accessToken()).isEqualTo("access-token");
    assertThat(result.expiresIn()).isEqualTo(1800);
    assertThat(result.nickname()).isEqualTo("떡볶이");
    assertThat(result.role()).isEqualTo("MEMBER");

    // then: 로그인한 회원 id로 발급한 Refresh 토큰과 TTL(1일)을 응답에 담음
    assertThat(result.refreshToken()).isEqualTo("refresh-token");
    assertThat(result.refreshTokenTtl()).isEqualTo(Duration.ofDays(1));
  }

  @Test
  @DisplayName("없는 이메일이면 LOGIN_FAILED, 토큰을 발급하지 않음")
  void login_emailNotFound() {
    given(memberLocker.lockByEmail(EMAIL)).willReturn(Optional.empty());

    assertThatThrownBy(() -> loginService.login(new LoginCommand(EMAIL, PASSWORD)))
            .isInstanceOf(BusinessException.class)
            .extracting("errorCode")
            .isEqualTo(MemberErrorCode.LOGIN_FAILED);

    then(jwtProvider).shouldHaveNoInteractions();
    then(refreshTokenIssuer).shouldHaveNoInteractions();
  }

  @Test
  @DisplayName("비밀번호가 틀리면 없는 이메일과 같은 LOGIN_FAILED, 토큰을 발급하지 않음")
  void login_wrongPassword() {
    given(memberLocker.lockByEmail(EMAIL)).willReturn(Optional.of(member()));
    given(passwordEncoder.matches("wrong1234", ENCODED_PASSWORD)).willReturn(false);

    assertThatThrownBy(() -> loginService.login(new LoginCommand(EMAIL, "wrong1234")))
            .isInstanceOf(BusinessException.class)
            .extracting("errorCode")
            .isEqualTo(MemberErrorCode.LOGIN_FAILED);

    then(jwtProvider).shouldHaveNoInteractions();
    then(accessIssueTimeGuard).should(never()).issuableNow(anyLong());
    then(refreshTokenIssuer).shouldHaveNoInteractions();
  }

  @Test
  @DisplayName("탈퇴 회원이면 없는 이메일과 같은 LOGIN_FAILED, 비밀번호 확인 · 토큰 발급 없음")
  void login_deletedMember() {
    Member member = member();
    ReflectionTestUtils.setField(member, "status", MemberStatus.DELETED);
    given(memberLocker.lockByEmail(EMAIL)).willReturn(Optional.of(member));

    assertThatThrownBy(() -> loginService.login(new LoginCommand(EMAIL, PASSWORD)))
            .isInstanceOf(BusinessException.class)
            .extracting("errorCode")
            .isEqualTo(MemberErrorCode.LOGIN_FAILED);

    then(passwordEncoder).shouldHaveNoInteractions();
    then(accessIssueTimeGuard).should(never()).issuableNow(anyLong());
    then(jwtProvider).shouldHaveNoInteractions();
    then(refreshTokenIssuer).shouldHaveNoInteractions();
  }

  @Test
  @DisplayName("LoginResult를 문자열로 출력해도 토큰 원문은 보이지 않음")
  void loginResult_toStringHidesTokens() {
    LoginResult result = new LoginResult(1L,"access-token", 1800, "떡볶이", "MEMBER",
            "refresh-token", Duration.ofDays(1));

    assertThat(result.toString())
            .doesNotContain("access-token")
            .doesNotContain("refresh-token");
  }
}
