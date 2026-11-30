package com.justcommit.backend.member.member.application;

import com.justcommit.backend.common.exception.BusinessException;
import com.justcommit.backend.member.auth.application.RevocationOutcomeUnknownException;
import com.justcommit.backend.member.auth.application.RevocationResult;
import com.justcommit.backend.member.auth.application.TokenRevocationService;
import com.justcommit.backend.member.auth.domain.RevocationReason;
import com.justcommit.backend.member.auth.infrastructure.redis.PasswordFailureStore;
import com.justcommit.backend.member.domain.MemberStatus;
import com.justcommit.backend.member.domain.exception.MemberErrorCode;
import com.justcommit.backend.member.domain.exception.PasswordChangeLockedException;
import com.justcommit.backend.member.infrastructure.repository.MemberRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 비밀번호 변경 (#411). 바꾸면 모든 기기 로그아웃 (#409 토큰 폐기).
 * 트랜잭션을 열지 않는다: 현재 비밀번호 확인 · 저장은 revoke()의 회원 잠금 · 트랜잭션 안에서 하고, 실패하면 전부 롤백된다.
 * 현재 비밀번호를 같은 인증 버전에서 5번 틀리면 24시간 429 PASSWORD_CHANGE_LOCKED (#412).
 * 잠금 전후 두 번 확인하고, 틀리면 잠금을 풀기 전에 기록해 동시 요청도 같은 한도를 따른다
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PasswordChangeService {

  // 현재 비밀번호 실패 한도. 탈퇴 재확인(#407)도 같은 횟수 · 기간을 공유한다
  public static final int MAX_CURRENT_PASSWORD_FAILURES = 5;
  public static final Duration FAILURE_WINDOW = Duration.ofDays(1);
  private static final String RESULT_UNKNOWN_MESSAGE =
      "비밀번호 변경 결과를 확인하지 못했습니다. 새 비밀번호로 로그인해 확인해 주세요.";

  private final TokenRevocationService tokenRevocationService;
  private final PasswordEncoder passwordEncoder;
  private final MemberRepository memberRepository;
  private final PasswordFailureStore failureStore;

  public PasswordChangeResult changePassword(Long memberId, String currentPassword, String newPassword) {
    // 잠금 전 확인: 지금 인증 버전으로 막혔으면 새 비밀번호를 해시하지 않고 429 (회원이 없으면 잠금 안에서 기존대로 처리)
    memberRepository.findById(memberId).ifPresent(member -> requireNotLocked(memberId, member.getTokenVersion()));
    // 새 비밀번호 해시는 회원 상태와 무관해 잠금 전에 만든다 (잠금 안에서는 현재 비밀번호 확인 한 번만)
    String encodedNewPassword = passwordEncoder.encode(newPassword);
    // 잠금 안에서 확인한 변경 전 인증 버전 (잠금 전 조회와 실제 변경 사이에 버전이 달라질 수 있어 잠금 안의 값을 쓴다)
    AtomicInteger versionBeforeChange = new AtomicInteger();
    RevocationResult result;
    try {
      result = tokenRevocationService.revoke(memberId, RevocationReason.PASSWORD_CHANGED, member -> {
        if (member.getStatus() != MemberStatus.ACTIVE) { // 탈퇴 · 카카오 연결 해제(INACTIVE, #422)
          throw new BusinessException(MemberErrorCode.MEMBER_NOT_FOUND);
        }
        // 소셜 회원은 비밀번호가 없음
        if (member.getPassword() == null) {
          throw new BusinessException(MemberErrorCode.PASSWORD_NOT_SET);
        }
        // 잠근 회원의 버전으로 다시 확인: 잠금 전 확인 뒤 다른 요청이 오답을 기록했을 수 있다
        requireNotLocked(memberId, member.getTokenVersion());
        if (!passwordEncoder.matches(currentPassword, member.getPassword())) {
          // 잠금을 풀기 전에 기록해 동시 요청도 같은 한도를 따른다 (Redis라 DB 롤백과 무관하게 남음)
          failureStore.recordFailure(memberId, member.getTokenVersion(), FAILURE_WINDOW);
          throw new BusinessException(MemberErrorCode.INVALID_CURRENT_PASSWORD);
        }
        // 현재 비밀번호가 맞는 것을 확인했으니 문자열 비교로 충분 (BCrypt를 한 번 더 돌리지 않음). 실패 횟수에 넣지 않는다
        if (currentPassword.equals(newPassword)) {
          throw new BusinessException(MemberErrorCode.SAME_AS_CURRENT_PASSWORD);
        }
        versionBeforeChange.set(member.getTokenVersion());
        member.changePassword(encodedNewPassword);
      });
    } catch (RevocationOutcomeUnknownException e) {
      // 커밋 여부를 모르므로 실패 횟수를 지우지 않는다
      throw new BusinessException(MemberErrorCode.RESULT_UNKNOWN, RESULT_UNKNOWN_MESSAGE);
    }
    clearFailures(memberId, versionBeforeChange.get());
    return new PasswordChangeResult(result == RevocationResult.COMPLETED);
  }

  // 같은 인증 버전에서 한도만큼 틀렸으면 429 + 남은 초
  private void requireNotLocked(Long memberId, int tokenVersion) {
    long retryAfterSeconds = failureStore.retryAfterSeconds(memberId, tokenVersion, MAX_CURRENT_PASSWORD_FAILURES);
    if (retryAfterSeconds > 0) {
      throw new PasswordChangeLockedException(retryAfterSeconds);
    }
  }

  // 커밋 뒤 변경 전 버전의 실패 횟수만 지운다. 비밀번호는 이미 바뀌었으니 실패해도 로그만 남기고 성공으로 응답
  private void clearFailures(Long memberId, int tokenVersionBeforeChange) {
    try {
      failureStore.clear(memberId, tokenVersionBeforeChange);
    } catch (RuntimeException e) {
      log.warn("비밀번호 실패 횟수 초기화 실패 (새 인증 버전에는 적용되지 않음): memberId={}", memberId, e);
    }
  }
}
