package com.justcommit.backend.member.withdrawal.infrastructure.metrics;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

@Slf4j
@Component
public class WithdrawalTimers {

  public enum Stage {
    PARALLEL_CHECK("parallel.check", "allowed", "blocked", "unavailable", "error"),
    FINAL_TRANSACTION("final.transaction", "committed", "rolled_back", "commit_unknown", "error"),
    REDIS_RECORD_CUTOFF("redis.record.cutoff", "updated", "unchanged", "error"),
    KAKAO_UNLINK("kakao.unlink", "success", "already_unlinked", "http_error", "transport_error", "error");

    private final String name;
    private final String[] outcomes;

    Stage(String suffix, String... outcomes) {
      this.name = "replant.member.withdrawal." + suffix;
      this.outcomes = outcomes;
    }
  }

  private final Map<Stage, Map<String, Timer>> timers = new EnumMap<>(Stage.class);

  public WithdrawalTimers(MeterRegistry registry) {
    for (Stage stage : Stage.values()) {
      Map<String, Timer> byOutcome = new HashMap<>();
      for (String outcome : stage.outcomes) {
        try {
          byOutcome.put(outcome, Timer.builder(stage.name).tag("outcome", outcome).register(registry));
        } catch (RuntimeException e) {
          log.warn("탈퇴 타이머 등록 실패: stage={}, outcome={}, error={}",
              stage, outcome, e.getClass().getSimpleName());
        }
      }
      timers.put(stage, Map.copyOf(byOutcome));
    }
  }

  public void record(Stage stage, String outcome, long elapsedNanos) {
    Timer timer = timers.get(stage).get(outcome);
    if (timer == null) {
      return;
    }
    try {
      timer.record(elapsedNanos, TimeUnit.NANOSECONDS);
    } catch (RuntimeException e) {
      log.debug("탈퇴 타이머 기록 실패: stage={}, outcome={}, error={}",
          stage, outcome, e.getClass().getSimpleName());
    }
  }
}
