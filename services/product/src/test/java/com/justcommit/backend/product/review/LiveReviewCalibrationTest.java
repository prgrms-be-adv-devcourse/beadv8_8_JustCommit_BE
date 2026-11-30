package com.justcommit.backend.product.review;

import com.justcommit.backend.common.config.JpaAuditingConfig;
import com.justcommit.backend.product.banned.application.BannedListService;
import com.justcommit.backend.product.config.ClockConfig;
import com.justcommit.backend.product.image.application.ImageData;
import com.justcommit.backend.product.review.application.ReviewEngineException;
import com.justcommit.backend.product.review.ReviewCalibrationSupport.EngineRecord;
import com.justcommit.backend.product.review.application.ReviewJudgeProvider;
import com.justcommit.backend.product.review.domain.PlantIdentification;
import com.justcommit.backend.product.review.domain.ReviewVerdict;
import com.justcommit.backend.product.review.infrastructure.HaikuPlantIdentifier;
import com.justcommit.backend.product.review.infrastructure.OpenAiModerationClient;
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
import org.springframework.web.client.RestClient;
import com.justcommit.backend.common.testcontainers.SharedPostgres;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

// 기준값 0.3 · 0.7 실측용 (실제 OpenAI · Anthropic 호출, 비용 발생). CI · 평소 빌드에서는 건너뜀
// 실행: REVIEW_SAMPLES_DIR · OPENAI_API_KEY · ANTHROPIC_API_KEY 환경변수를 넣고
//   ./gradlew :services:product:test --tests '*LiveReviewCalibrationTest'
// 표본 폴더에 사진과 samples.csv (머리줄 포함):
//   images,species,expected,title
//   monstera1.jpg;monstera2.jpg,몬스테라,APPROVED,
//   seed.jpg,몬스테라,REJECTED,
//   blur.jpg,기타,MANUAL,
// species = 판매자가 고른 품종 이름(V4 품종 이름 또는 학명, "기타"면 기타), expected = 기대 결과(APPROVED · REJECTED · MANUAL, | 로 여러 개)
// samples.csv가 없으면 실험 폴더를 그대로 읽음: 3차(드라이브 plant-test-v3: photos/ + labels_v3.csv)
// 또는 실판매(심폴 plant-test-simpol: photos/ + labels_simpol.csv, 상품 제목도 글 검사에 넣음)
// 결과: 묶음별 결과 · 사유 요약(콘솔), build/review-calibration.csv (사진별 후보 · 확신도 · 판정 · 기대와 일치 여부),
//   build/review-engine-results.jsonl (엔진 결과 원본, REVIEW_ENGINE_OUT으로 경로 변경) → ReviewReplayTest로 API 호출 없이 다시 판정
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({JpaAuditingConfig.class, ClockConfig.class, ReviewJudgeProvider.class, BannedListService.class})
@Testcontainers(disabledWithoutDocker = true)
@EnabledIfEnvironmentVariable(named = "REVIEW_SAMPLES_DIR", matches = ".+")
class LiveReviewCalibrationTest {

    @DynamicPropertySource
    static void postgresProperties(DynamicPropertyRegistry registry) {
        SharedPostgres.register(registry);
    }

    @Autowired ReviewJudgeProvider judgeProvider;
    @Autowired BannedListService bannedListService;
    @Autowired SpeciesRepository speciesRepository;

    @Test
    void 실제_사진으로_기준값_확인() throws IOException {
        Path dir = Path.of(System.getenv("REVIEW_SAMPLES_DIR"));
        String openAiKey = System.getenv().getOrDefault("OPENAI_API_KEY", "");
        String anthropicKey = System.getenv().getOrDefault("ANTHROPIC_API_KEY", "");
        assertThat(openAiKey).as("OPENAI_API_KEY").isNotBlank();
        assertThat(anthropicKey).as("ANTHROPIC_API_KEY").isNotBlank();

        OpenAiModerationClient moderation = new OpenAiModerationClient(RestClient.builder(), "https://api.openai.com",
                openAiKey, Duration.ofSeconds(1), Duration.ofSeconds(5), Duration.ofSeconds(20));
        HaikuPlantIdentifier haiku = new HaikuPlantIdentifier(anthropicKey);

        Map<String, String> scientificByName = speciesRepository.findAll().stream()
                .filter(s -> s.getScientificName() != null)
                .collect(Collectors.toMap(Species::getName, Species::getScientificName, (a, b) -> a));
        List<String> bannedNames = bannedListService.promptNames();

        List<EngineRecord> records = new ArrayList<>();
        for (String[] row : readSamples(dir)) {
            String imagesCol = row[0];
            String speciesName = row[1];
            String expected = row[2];
            String title = row[3];
            String group = row[4];
            Path photoDir = Files.isDirectory(dir.resolve("photos")) ? dir.resolve("photos") : dir;

            List<ImageData> images = new ArrayList<>();
            for (String file : imagesCol.split(";")) {
                Path p = photoDir.resolve(file.trim());
                String type = file.toLowerCase().endsWith(".png") ? "image/png" : "image/jpeg";
                images.add(new ImageData(Files.readAllBytes(p), type));
            }

            try {
                boolean imageFlagged = false;
                for (ImageData image : images) {
                    imageFlagged |= moderation.isImageFlagged(image);
                }
                boolean textFlagged = !title.isEmpty() && moderation.isTextFlagged(title);
                PlantIdentification plant = haiku.identify(images, bannedNames);
                records.add(EngineRecord.of(imagesCol, group, speciesName, expected, title, imageFlagged, textFlagged, plant));
            } catch (ReviewEngineException e) {
                // 한 건 실패로 전체를 멈추지 않고 기록만 (재처리 대상인 엔진 오류)
                records.add(EngineRecord.error(imagesCol, group, speciesName, expected, title,
                        e.getMessage().replace(',', ' ')));
            }
        }

        // 엔진 결과를 먼저 저장 → 규칙을 바꿀 때는 ReviewReplayTest로 다시 판정만
        Path engineOut = Path.of(System.getenv().getOrDefault("REVIEW_ENGINE_OUT", "build/review-engine-results.jsonl"));
        ReviewCalibrationSupport.writeRecords(engineOut, records);
        System.out.println("엔진 결과: " + engineOut.toAbsolutePath());

        List<ReviewVerdict> verdicts = records.stream()
                .map(r -> ReviewCalibrationSupport.judge(judgeProvider.get(), bannedListService, scientificByName, r))
                .toList();
        ReviewCalibrationSupport.report("사진 검수 기준값 실측", records, verdicts, Path.of("build", "review-calibration.csv"));
    }

    // 표본 한 줄 = {사진들, 판매자 품종, 기대 결과(| 로 여러 개), 제목, 묶음(실험 라벨만)}
    // samples.csv가 있으면 그것을, 없으면 실험 라벨(labels_v3.csv · labels_simpol.csv)을 읽고 묶음(group)으로 기대 결과를 정함
    private static List<String[]> readSamples(Path dir) throws IOException {
        List<String[]> rows = new ArrayList<>();
        Path samples = dir.resolve("samples.csv");
        if (Files.exists(samples)) {
            List<String> lines = Files.readAllLines(samples, StandardCharsets.UTF_8);
            for (String line : lines.subList(1, lines.size())) {
                if (line.isBlank()) {
                    continue;
                }
                String[] c = line.split(",", -1);
                rows.add(new String[]{c[0].trim(), c[1].trim(), c.length > 2 ? c[2].trim() : "",
                        c.length > 3 ? c[3].trim() : "", ""});
            }
            return rows;
        }
        // 실험 라벨: 3차(labels_v3.csv, Commons) 또는 실판매(labels_simpol.csv, 심폴 · product_title 열 있음)
        // 머리줄 이름으로 열을 찾음. file,group,...,seller_species[,subgroup,needs_check,product_title]
        Path labels = Files.exists(dir.resolve("labels_v3.csv")) ? dir.resolve("labels_v3.csv") : dir.resolve("labels_simpol.csv");
        List<String> lines = Files.readAllLines(labels, StandardCharsets.UTF_8);
        List<String> header = parseCsvLine(lines.get(0).replace("\uFEFF", ""));
        int fileCol = header.indexOf("file");
        int groupCol = header.indexOf("group");
        int sellerCol = header.indexOf("seller_species");
        int titleCol = header.indexOf("product_title");
        for (String line : lines.subList(1, lines.size())) {
            if (line.isBlank()) {
                continue;
            }
            List<String> c = parseCsvLine(line);
            String group = c.get(groupCol).trim();
            String seller = c.get(sellerCol).trim();
            String expected = switch (group) {
                case "market" -> "APPROVED";
                case "bad_photo" -> "APPROVED|MANUAL";               // 흐린 · 어두운 사진은 관리자 확인도 허용
                case "mismatch" -> "MANUAL";                          // 품종 불일치
                case "not_plant", "form" -> "REJECTED";               // 식물 아님 · 씨앗 · 삽수 · 구근
                case "banned", "disguise" -> "REJECTED|MANUAL";       // 금지 품종은 통과만 아니면 됨
                case "lookalike" -> "OTHER".equals(seller) ? "MANUAL" : "APPROVED|MANUAL";
                default -> "";
            };
            String title = titleCol >= 0 && titleCol < c.size() ? c.get(titleCol).trim() : "";
            rows.add(new String[]{c.get(fileCol).trim(), seller, expected, title, group});
        }
        return rows;
    }

    // 따옴표로 감싼 칸(쉼표 · "" 포함)을 처리하는 CSV 한 줄 파서. 실판매 상품 제목에 쉼표가 들어 있음
    private static List<String> parseCsvLine(String line) {
        List<String> cells = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (quoted) {
                if (ch == '"' && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    cell.append('"');
                    i++;
                } else if (ch == '"') {
                    quoted = false;
                } else {
                    cell.append(ch);
                }
            } else if (ch == '"') {
                quoted = true;
            } else if (ch == ',') {
                cells.add(cell.toString());
                cell.setLength(0);
            } else {
                cell.append(ch);
            }
        }
        cells.add(cell.toString());
        return cells;
    }
}
