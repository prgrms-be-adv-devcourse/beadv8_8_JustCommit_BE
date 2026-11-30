package com.justcommit.backend.member.domain;

// 회원 권한. 권한 순서는 ADMIN > SELLER > MEMBER지만 Spring Security 계층(RoleHierarchy)은 설정하지 않았다
// → hasRole("SELLER")는 SELLER만 통과하고 ADMIN은 통과하지 않는다
public enum Role {
  MEMBER,
  SELLER,
  ADMIN
}
