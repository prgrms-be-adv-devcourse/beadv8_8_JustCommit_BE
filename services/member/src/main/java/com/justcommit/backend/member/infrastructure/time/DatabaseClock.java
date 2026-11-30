package com.justcommit.backend.member.infrastructure.time;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.OffsetDateTime;

/**
 * DB 서버의 현재 시각 (#409). Access 발급 시각과 폐기 시각을 같은 곳(DB)에서 읽기 위해 쓴다.
 * clock_timestamp()를 쓴다: now()는 트랜잭션 시작 시각이라 잠금 대기 전 값일 수 있다.
 * 진행 중인 트랜잭션의 연결로 실행되며, 기존 회원은 회원 잠금과 검사를 마친 뒤 호출한다
 */
@Component
@RequiredArgsConstructor
public class DatabaseClock {

  private static final String CLOCK_SQL = "select clock_timestamp()";

  private final JdbcTemplate jdbcTemplate;

  public Instant now() {
    OffsetDateTime now = jdbcTemplate.queryForObject(CLOCK_SQL, OffsetDateTime.class);
    if (now == null) {
      throw new IllegalStateException("DB 시각을 읽지 못했습니다.");
    }
    return now.toInstant();
  }
}
