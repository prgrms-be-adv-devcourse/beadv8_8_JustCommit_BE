package com.justcommit.backend.product.review;

import com.justcommit.backend.common.config.JpaAuditingConfig;
import com.justcommit.backend.common.testcontainers.SharedPostgres;
import com.justcommit.backend.product.banned.application.BannedListService;
import com.justcommit.backend.product.config.ClockConfig;
import com.justcommit.backend.product.review.ReviewCalibrationSupport.EngineRecord;
import com.justcommit.backend.product.review.application.ReviewJudgeProvider;
import com.justcommit.backend.product.review.domain.ReviewVerdict;
import com.justcommit.backend.product.species.domain.Species;
import com.justcommit.backend.product.species.infrastructure.SpeciesRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

// 저장된 엔진 결과(LiveReviewCalibrationTest가 만든 review-engine-results.jsonl)를 지금 판정 규칙으로 다시 판정
// 외부 API를 부르지 않아 비용 없음. 판정 규칙을 바꾼 앞뒤로 돌려 결과 · 사유 요약을 비교
// 실행: REVIEW_ENGINE_RESULTS=<jsonl 경로> ./gradlew :services:product:test --tests '*ReviewReplayTest'
// REVIEW_REPLAY_DROP_TITLE=true면 제목을 비우고 판정 (위장 판매자가 제목에 금지어를 쓰지 않을 때 사진만으로 막히는지)
// 결과: 묶음별 결과 · 사유 요약(콘솔), build/review-replay.csv (사진별)
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({JpaAuditingConfig.class, ClockConfig.class, ReviewJudgeProvider.class, BannedListService.class})
@Testcontainers(disabledWithoutDocker = true)
@EnabledIfEnvironmentVariable(named = "REVIEW_ENGINE_RESULTS", matches = ".+")
class ReviewReplayTest {

    @DynamicPropertySource
    static void postgresProperties(DynamicPropertyRegistry registry) {
        SharedPostgres.register(registry);
    }

    @Autowired ReviewJudgeProvider judgeProvider;
    @Autowired BannedListService bannedListService;
    @Autowired SpeciesRepository speciesRepository;

    @Test
    void 저장된_엔진_결과로_다시_판정() throws IOException {
        List<EngineRecord> records = ReviewCalibrationSupport.readRecords(Path.of(System.getenv("REVIEW_ENGINE_RESULTS")));
        boolean dropTitle = Boolean.parseBoolean(System.getenv("REVIEW_REPLAY_DROP_TITLE"));
        if (dropTitle) {
            records = records.stream().map(EngineRecord::withoutTitle).toList();
        }
        Map<String, String> scientificByName = speciesRepository.findAll().stream()
                .filter(s -> s.getScientificName() != null)
                .collect(Collectors.toMap(Species::getName, Species::getScientificName, (a, b) -> a));

        List<ReviewVerdict> verdicts = records.stream()
                .map(r -> ReviewCalibrationSupport.judge(judgeProvider.get(), bannedListService, scientificByName, r))
                .toList();
        ReviewCalibrationSupport.report(dropTitle ? "저장된 엔진 결과 재판정 (제목 없음)" : "저장된 엔진 결과 재판정", records, verdicts, Path.of("build", "review-replay.csv"));
    }
}
