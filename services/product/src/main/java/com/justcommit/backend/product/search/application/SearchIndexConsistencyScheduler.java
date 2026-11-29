package com.justcommit.backend.product.search.application;

import com.justcommit.backend.common.exception.BusinessException;
import com.justcommit.backend.product.exception.ProductErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

// 하루 한 번 새벽에 DB와 검색 인덱스를 비교해 어긋난 문서만 고친다 (#637, docs/reference/schedulers.md).
// 파드마다 같은 시각에 돌지만 작업 행 잠금으로 한 곳만 등록되고, 재색인 · 전체 색인이 돌고 있으면 건너뛴다.
// 끄려면 custom.search.consistency-check.enabled=false
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "custom.search.consistency-check.enabled", havingValue = "true", matchIfMissing = true)
public class SearchIndexConsistencyScheduler {

    private final SearchIndexJobService jobService;

    @Scheduled(cron = "${custom.search.consistency-check.cron:0 0 4 * * *}", zone = "Asia/Seoul")
    public void check() {
        try {
            jobService.requestConsistencyCheck();
        } catch (BusinessException e) {
            if (e.getErrorCode() != ProductErrorCode.SEARCH_INDEXING_IN_PROGRESS) {
                throw e;
            }
            log.info("다른 색인 작업이 돌고 있어(또는 다른 서버가 먼저 등록해) 이번 검색 정합성 점검은 건너뜀");
        }
    }
}
