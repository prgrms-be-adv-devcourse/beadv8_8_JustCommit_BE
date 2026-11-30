package com.justcommit.backend.member.presentation;

// 요청 DTO가 함께 쓰는 입력값 정리
public final class RequestValues {

  private RequestValues() {
  }

  // 선택 입력값은 빈 문자열("", "  ")을 NULL로 통일
  public static String blankToNull(String value) {
    return (value == null || value.isBlank()) ? null : value;
  }
}
