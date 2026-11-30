package com.justcommit.backend.member.member.presentation.dto;

import com.justcommit.backend.member.member.application.NicknameChangeResult;

public record NicknameChangeResponse(
    Long memberId,
    String nickname
) {
  public static NicknameChangeResponse from(NicknameChangeResult result) {
    return new NicknameChangeResponse(result.memberId(), result.nickname());
  }
}
