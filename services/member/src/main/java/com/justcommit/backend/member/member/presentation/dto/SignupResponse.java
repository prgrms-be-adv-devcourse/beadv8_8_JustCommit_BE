package com.justcommit.backend.member.member.presentation.dto;

import com.justcommit.backend.member.member.application.SignupResult;

public record SignupResponse(
        Long memberId,
        String nickname
) {
  public static SignupResponse from(SignupResult result) {
    return new SignupResponse(result.memberId(), result.nickname());
  }
}
