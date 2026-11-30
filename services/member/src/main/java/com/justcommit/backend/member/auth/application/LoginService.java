package com.justcommit.backend.member.auth.application;

import com.justcommit.backend.common.exception.BusinessException;
import com.justcommit.backend.member.domain.Member;
import com.justcommit.backend.member.domain.MemberEmail;
import com.justcommit.backend.member.domain.MemberStatus;
import com.justcommit.backend.member.domain.exception.MemberErrorCode;
import com.justcommit.backend.member.infrastructure.lock.MemberLocker;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.time.Instant;

// 이메일·비밀번호 로그인
@Service
@RequiredArgsConstructor
public class LoginService {

  private final MemberLocker memberLocker;
  private final PasswordEncoder passwordEncoder;
  private final LoginTokenIssuer loginTokenIssuer;
  private final AccessIssueTimeGuard accessIssueTimeGuard;

  // 트랜잭션은 AccessIssueTimeGuard가 연다 (#546): 폐기와 같은 초면 롤백하고(회원 잠금 해제) 다음 초까지 기다린 뒤
  // 아래 처리를 처음부터 다시 실행한다. 그래서 이 메서드에는 @Transactional을 붙이지 않는다
  public LoginResult login(LoginCommand command) {
    String email = MemberEmail.normalize(command.email());
    return accessIssueTimeGuard.runWithRetry(() -> loginInTransaction(email, command.password()));
  }

  // 로그인: 회원 행 잠금 조회 → 탈퇴 회원 · 비밀번호 확인 → 발급 시각 확인 → Access 발급 → Refresh 발급 · Redis 저장 → 커밋
  // 비밀번호 변경 · 탈퇴(같은 회원 행 잠금)와 겹치면 한쪽이 끝날 때까지 기다리고, 잠근 뒤 읽은 값으로 판단 (#409)
  private LoginResult loginInTransaction(String email, String password) {
    // 없는 이메일 · 탈퇴 회원 · 비밀번호 불일치를 같은 에러로 처리 (탈퇴 여부를 드러내지 않음)
    Member member = memberLocker.lockByEmail(email)
        .filter(found -> found.getStatus() != MemberStatus.DELETED)
        .orElseThrow(() -> new BusinessException(MemberErrorCode.LOGIN_FAILED));
    if (!passwordEncoder.matches(password, member.getPassword())) {
      throw new BusinessException(MemberErrorCode.LOGIN_FAILED);
    }

    // 회원 잠금과 검사를 마친 뒤 DB 시각을 읽어 Access 발급 시각으로 (#409)
    // 최근 폐기 시각과 같은 초면 여기서 중단되고, Refresh는 아직 저장하지 않은 상태다 (#546)
    Instant issuedAt = accessIssueTimeGuard.issuableNow(member.getId());
    return loginTokenIssuer.issue(member, issuedAt);
  }
}
