package com.justcommit.backend.product.search.application;

import com.justcommit.backend.common.exception.BusinessException;
import com.justcommit.backend.product.exception.ProductErrorCode;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;

// 하루 한 번 새벽에 DB와 검색 인덱스를 비교해 어긋난 문서만 고친다 (#637, docs/reference/schedulers.md).
// 파드마다 같은 시각에 돌지만 작업 행 잠금 · 회차(예정 실행 시각) 유니크로 회차마다 한 곳만 등록되고,
// 재색인 · 전체 색인이 돌고 있으면 건너뛴다. 끄려면 custom.search.consistency-check.enabled=false
@Slf4j
@Component
@ConditionalOnProperty(name = "custom.search.consistency-check.enabled", havingValue = "true", matchIfMissing = true)
public class SearchIndexConsistencyScheduler {

    static final ZoneId ZONE = ZoneId.of("Asia/Seoul");

    private final SearchIndexJobService jobService;
    private final CronExpression cron;
    private final Clock clock;

    public SearchIndexConsistencyScheduler(SearchIndexJobService jobService,
                                           @Value("${custom.search.consistency-check.cron:0 0 4 * * *}") String cron,
                                           Clock clock) {
        this.jobService = jobService;
        this.cron = CronExpression.parse(cron);
        this.clock = clock;
    }

    @Scheduled(cron = "${custom.search.consistency-check.cron:0 0 4 * * *}", zone = "Asia/Seoul")
    public void check() {
        LocalDateTime scheduledFor = currentSlot();
        try {
            jobService.requestConsistencyCheck(scheduledFor);
        } catch (BusinessException e) {
            if (e.getErrorCode() != ProductErrorCode.SEARCH_INDEXING_IN_PROGRESS) {
                throw e;
            }
            log.info("다른 색인 작업이 돌고 있거나 이번 회차({})를 다른 서버가 먼저 등록해 검색 정합성 점검은 건너뜀", scheduledFor);
        }
    }

    // 지금 실행하는 회차 = 지금 이하인 가장 늦은 cron 시각 (늦게 깬 파드도 같은 값). 작업 시각과 같은 시간대(clock)로 저장
    LocalDateTime currentSlot() {
        ZonedDateTime now = ZonedDateTime.now(clock).withZoneSameInstant(ZONE);
        ZonedDateTime slot = null;
        for (ZonedDateTime next = cron.next(now.minusDays(1)); next != null && !next.isAfter(now);
                next = cron.next(next)) {
            slot = next;
        }
        // cron이 하루보다 드물면 하루 안에 회차가 없을 수 있음: 그때는 지금 시각을 회차로
        ZonedDateTime chosen = slot == null ? now : slot;
        return chosen.withZoneSameInstant(clock.getZone()).toLocalDateTime();
    }
}
