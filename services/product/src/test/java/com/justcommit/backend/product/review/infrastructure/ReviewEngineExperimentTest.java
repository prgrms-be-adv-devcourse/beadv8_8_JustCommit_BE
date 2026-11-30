package com.justcommit.backend.product.review.infrastructure;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.models.messages.Base64ImageSource;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.ImageBlockParam;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.StructuredMessage;
import com.anthropic.models.messages.StructuredOutputConfig;
import com.anthropic.models.messages.TextBlockParam;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.justcommit.backend.common.config.JpaAuditingConfig;
import com.justcommit.backend.common.testcontainers.SharedPostgres;
import com.justcommit.backend.product.banned.application.BannedListService;
import com.justcommit.backend.product.config.ClockConfig;
import com.justcommit.backend.product.image.application.ImageData;
import com.justcommit.backend.product.review.ReviewCalibrationSupport;
import com.justcommit.backend.product.review.ReviewCalibrationSupport.EngineRecord;
import com.justcommit.backend.product.review.application.ReviewEngineException;
import com.justcommit.backend.product.review.application.ReviewJudgeProvider;
import com.justcommit.backend.product.review.domain.PlantIdentification;
import com.justcommit.backend.product.review.domain.ReviewVerdict;
import com.justcommit.backend.product.review.domain.enums.ManualReason;
import com.justcommit.backend.product.review.domain.enums.ReviewDecision;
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
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

// #677 엔진 쪽 실험 (실제 Anthropic 호출, 비용 발생). 평소 빌드에서는 건너뜀
// 저장된 엔진 결과(LiveReviewCalibrationTest의 jsonl)를 기준으로, 엔진만 바꿔 다시 부르고 판정은 지금 ReviewJudge로
//   REVIEW_EXPERIMENT = verify · prompt · multi 중 쉼표로 여러 개
//   - verify: 품종 불일치(제목 있음 · 없음 중 하나라도)인 사진만 Haiku에 "판매자 품종의 속이 맞는지" 한 번 더 물음
//   - prompt: 후보를 여러 속으로 나눠 달라는 지시를 더한 프롬프트로 전체 사진을 다시 식별
//   - multi: 운영처럼 상품 하나의 사진(_01 · _02)을 한 번에 보내 식별 (지금 프롬프트)
//   REVIEW_ENGINE_RESULTS · REVIEW_SAMPLES_DIR · ANTHROPIC_API_KEY, 결과는 REVIEW_EXPERIMENT_OUT(기본 build/review-experiments)
// Moderation 결과는 저장된 값을 그대로 씀 (OpenAI는 부르지 않음)
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({JpaAuditingConfig.class, ClockConfig.class, ReviewJudgeProvider.class, BannedListService.class})
@Testcontainers(disabledWithoutDocker = true)
@EnabledIfEnvironmentVariable(named = "REVIEW_EXPERIMENT", matches = ".+")
class ReviewEngineExperimentTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final double[] VERIFY_THRESHOLDS = {0.5, 0.6, 0.7, 0.8, 0.9};
    private static final List<String> GROUPS = List.of("market", "banned", "disguise", "lookalike");

    @DynamicPropertySource
    static void postgresProperties(DynamicPropertyRegistry registry) {
        SharedPostgres.register(registry);
    }

    @Autowired ReviewJudgeProvider judgeProvider;
    @Autowired BannedListService bannedListService;
    @Autowired SpeciesRepository speciesRepository;

    private Path photoDir;
    private Path outDir;
    private AnthropicClient client;
    private ExecutorService pool;
    private List<String> bannedNames;
    private Map<String, String> scientificByName;
    private Map<String, String> nameByScientific;

    @Test
    void 엔진_실험() throws Exception {
        String apiKey = System.getenv().getOrDefault("ANTHROPIC_API_KEY", "");
        assertThat(apiKey).as("ANTHROPIC_API_KEY").isNotBlank();
        Path samples = Path.of(System.getenv("REVIEW_SAMPLES_DIR"));
        photoDir = Files.isDirectory(samples.resolve("photos")) ? samples.resolve("photos") : samples;
        outDir = Path.of(System.getenv().getOrDefault("REVIEW_EXPERIMENT_OUT", "build/review-experiments"));
        Files.createDirectories(outDir);
        client = AnthropicOkHttpClient.builder().apiKey(apiKey).maxRetries(2).timeout(Duration.ofSeconds(60)).build();
        pool = Executors.newFixedThreadPool(Integer.parseInt(System.getenv().getOrDefault("REVIEW_EXPERIMENT_THREADS", "4")));
        bannedNames = bannedListService.promptNames();
        List<Species> species = speciesRepository.findAll().stream().filter(s -> s.getScientificName() != null).toList();
        scientificByName = species.stream().collect(Collectors.toMap(Species::getName, Species::getScientificName, (a, b) -> a));
        nameByScientific = species.stream().collect(Collectors.toMap(Species::getScientificName, Species::getName, (a, b) -> a));

        List<EngineRecord> base = ReviewCalibrationSupport.readRecords(Path.of(System.getenv("REVIEW_ENGINE_RESULTS")));
        Set<String> experiments = Set.of(System.getenv("REVIEW_EXPERIMENT").split(","));
        try {
            if (experiments.contains("verify")) {
                verify(base);
            }
            if (experiments.contains("prompt")) {
                reidentify("prompt", base, r -> identify(images(r.images()), promptWithGenusSpread(bannedNames)));
            }
            if (experiments.contains("multi")) {
                reidentify("multi", byProduct(base), r -> identify(images(r.images()), HaikuPlantIdentifier.systemPrompt(bannedNames)));
            }
        } finally {
            pool.shutdownNow();
        }
    }

    // ---------- verify: 품종 불일치만 한 번 더 확인 ----------

    record VerifyAnswer(
            @JsonPropertyDescription("사진 속 식물이 판매자가 고른 속이면 true") boolean sameGenus,
            @JsonPropertyDescription("판매자가 고른 속일 확률 0~1") double confidence,
            @JsonPropertyDescription("판매 금지 품종일 수 있으면 true") boolean possiblyBanned,
            @JsonPropertyDescription("판단 이유 한 문장 (한국어)") String reason) {
    }

    record VerifyResult(String images, String group, String species, boolean error, boolean sameGenus,
                        double confidence, boolean possiblyBanned, String reason) {
    }

    private void verify(List<EngineRecord> base) throws Exception {
        List<EngineRecord> targets = base.stream()
                .filter(r -> isMismatch(judge(r)) || isMismatch(judge(r.withoutTitle())))
                .toList();
        System.out.println("\n[verify] 품종 불일치 " + targets.size() + "건 다시 확인");
        List<VerifyResult> results = runAll(targets, r -> {
            String scientific = scientificByName.getOrDefault(r.species(), r.species());
            try {
                VerifyAnswer a = ask(images(r.images()), verifyPrompt(scientific, nameByScientific.get(scientific)),
                        "위 사진들은 상품 하나의 사진입니다. 판매자가 고른 품종이 맞는지 확인해 주세요.", VerifyAnswer.class);
                return new VerifyResult(r.images(), r.group(), r.species(), false, a.sameGenus(), a.confidence(),
                        a.possiblyBanned(), a.reason());
            } catch (ReviewEngineException e) {
                return new VerifyResult(r.images(), r.group(), r.species(), true, false, 0, false, e.getMessage());
            }
        });
        Files.write(outDir.resolve("verify.jsonl"), results.stream().map(JSON::writeValueAsString).toList(), StandardCharsets.UTF_8);

        Map<String, VerifyResult> byImages = results.stream()
                .collect(Collectors.toMap(VerifyResult::images, v -> v, (a, b) -> a));
        for (boolean dropTitle : new boolean[]{false, true}) {
            System.out.println("\n=== [verify] " + (dropTitle ? "제목 없음" : "제목 있음")
                    + " — 품종 불일치를 2차 확인으로 통과 (sameGenus · possiblyBanned 아님 · 확신도 ≥ 기준) ===");
            System.out.println("기준   " + GROUPS.stream().map(g -> g + "(통과/관리자/반려)").collect(Collectors.joining("  ")));
            for (double threshold : new double[]{Double.NaN, VERIFY_THRESHOLDS[0], VERIFY_THRESHOLDS[1],
                    VERIFY_THRESHOLDS[2], VERIFY_THRESHOLDS[3], VERIFY_THRESHOLDS[4]}) {
                Map<String, int[]> counts = new TreeMap<>();
                for (EngineRecord r : base) {
                    ReviewVerdict v = judge(dropTitle ? r.withoutTitle() : r);
                    ReviewDecision d = v.decision();
                    VerifyResult check = byImages.get(r.images());
                    if (!Double.isNaN(threshold) && isMismatch(v) && check != null && !check.error()
                            && check.sameGenus() && !check.possiblyBanned() && check.confidence() >= threshold) {
                        d = ReviewDecision.APPROVED;
                    }
                    counts.computeIfAbsent(r.group(), g -> new int[3])[d.ordinal()]++;
                }
                System.out.println((Double.isNaN(threshold) ? "없음 " : String.format("%.1f  ", threshold))
                        + GROUPS.stream().map(g -> format(counts.get(g))).collect(Collectors.joining("  ")));
            }
        }
    }

    private String verifyPrompt(String scientific, String koreanName) {
        String genus = scientific.trim().split("\\s+")[0];
        return """
                You check a seller's species claim on a Korean second-hand plant marketplace.
                The seller says the photos show: %s (%s).
                - sameGenus: true if the plant in the photos belongs to the genus %s (cultivars, hybrids and
                  variegated forms count). false if it is clearly a plant of another genus.
                - confidence: your probability from 0 to 1 that the plant belongs to the genus %s.
                - possiblyBanned: true if the plant may be one of these species that are illegal to sell in Korea:
                %s
                - reason: one short sentence in Korean.
                """.formatted(koreanName == null ? genus : koreanName, scientific, genus, genus,
                String.join(", ", bannedNames));
    }

    private static boolean isMismatch(ReviewVerdict v) {
        return v.manualReason() == ManualReason.SPECIES_MISMATCH;
    }

    // ---------- prompt · multi: 다시 식별해 엔진 결과를 새로 만들고 지금 규칙으로 판정 ----------

    private void reidentify(String name, List<EngineRecord> targets, Function<EngineRecord, PlantIdentification> engine)
            throws Exception {
        System.out.println("\n[" + name + "] " + targets.size() + "건 다시 식별");
        List<EngineRecord> records = runAll(targets, r -> {
            try {
                PlantIdentification plant = engine.apply(r);
                return new EngineRecord(r.images(), r.group(), r.species(), r.expected(), r.title(), false, null,
                        r.imageFlagged(), r.textFlagged(), plant.plant(),
                        plant.saleForm() == null ? null : plant.saleForm().name(),
                        plant.candidates().stream().map(c -> new ReviewCalibrationSupport.CandidateRecord(
                                c.scientificName(), c.koreanName(), c.confidence())).toList());
            } catch (ReviewEngineException e) {
                return EngineRecord.error(r.images(), r.group(), r.species(), r.expected(), r.title(),
                        String.valueOf(e.getMessage()).replace(',', ' '));
            }
        });
        ReviewCalibrationSupport.writeRecords(outDir.resolve("engine-" + name + ".jsonl"), records);
        ReviewCalibrationSupport.report("[" + name + "] 제목 있음", records,
                records.stream().map(this::judge).toList(), outDir.resolve(name + ".csv"));
        List<EngineRecord> noTitle = records.stream().map(EngineRecord::withoutTitle).toList();
        ReviewCalibrationSupport.report("[" + name + "] 제목 없음", noTitle,
                noTitle.stream().map(this::judge).toList(), outDir.resolve(name + "-notitle.csv"));
    }

    // 사진 한 장씩인 기록을 상품 하나(파일 이름 끝 _01 · _02만 다름)로 묶음. Moderation은 한 장이라도 걸리면 걸린 것
    private static List<EngineRecord> byProduct(List<EngineRecord> base) {
        Map<String, List<EngineRecord>> products = new LinkedHashMap<>();
        for (EngineRecord r : base) {
            String key = r.group() + "|" + r.species() + "|" + r.images().replaceAll("_\\d+\\.\\w+$", "");
            products.computeIfAbsent(key, k -> new ArrayList<>()).add(r);
        }
        return products.values().stream().map(rs -> {
            EngineRecord first = rs.get(0);
            return new EngineRecord(rs.stream().map(EngineRecord::images).collect(Collectors.joining(";")),
                    first.group(), first.species(), first.expected(), first.title(), false, null,
                    rs.stream().anyMatch(EngineRecord::imageFlagged), rs.stream().anyMatch(EngineRecord::textFlagged),
                    false, null, List.of());
        }).toList();
    }

    // 지금 프롬프트에 "후보를 여러 속으로" 지시를 더함. 금지 품종 지시는 그대로
    static String promptWithGenusSpread(List<String> bannedNames) {
        return HaikuPlantIdentifier.systemPrompt(bannedNames) + """
                - When the photos could fit more than one genus (for example variegated aroids, ferns or orchids that
                  look alike), use the second and third candidates for the other plausible genera instead of listing
                  several cultivars of the same species. Never list the same scientificName twice.
                - Plants sold here are often cultivars, hybrids or variegated forms; identify the genus even when the
                  species is uncertain.
                """;
    }

    // ---------- Haiku 호출 ----------

    private PlantIdentification identify(List<ImageData> images, String system) {
        HaikuPlantIdentifier.Answer answer = ask(images, system,
                "위 사진들은 중고 식물 마켓에 올라온 상품 하나의 사진입니다. 식물을 식별해 주세요.", HaikuPlantIdentifier.Answer.class);
        return HaikuPlantIdentifier.toDomain(answer);
    }

    private <T> T ask(List<ImageData> images, String system, String userText, Class<T> format) {
        List<ContentBlockParam> content = new ArrayList<>();
        for (ImageData image : images) {
            content.add(ContentBlockParam.ofImage(ImageBlockParam.builder()
                    .source(Base64ImageSource.builder()
                            .mediaType(Base64ImageSource.MediaType.of(image.mediaType()))
                            .data(Base64.getEncoder().encodeToString(image.bytes()))
                            .build())
                    .build()));
        }
        content.add(ContentBlockParam.ofText(TextBlockParam.builder().text(userText).build()));
        StructuredMessage<T> message;
        try {
            message = client.messages().create(MessageCreateParams.builder()
                    .model(HaikuPlantIdentifier.MODEL)
                    .maxTokens(HaikuPlantIdentifier.MAX_TOKENS)
                    .system(system)
                    .addUserMessageOfContentBlockParams(content)
                    .outputConfig(StructuredOutputConfig.<T>builder().format(format).effort(HaikuPlantIdentifier.EFFORT).build())
                    .build());
        } catch (RuntimeException e) {
            throw new ReviewEngineException("Haiku 요청 실패: " + e.getMessage(), e);
        }
        if (message.stopReason().map(r -> !r.equals(StopReason.END_TURN)).orElse(true)) {
            throw new ReviewEngineException("Haiku 응답이 끝나지 않음: " + message.stopReason().orElse(null));
        }
        return message.content().stream()
                .flatMap(block -> block.text().stream())
                .map(text -> text.text())
                .findFirst()
                .orElseThrow(() -> new ReviewEngineException("Haiku 응답에 결과가 없음"));
    }

    private List<ImageData> images(String imagesCol) {
        List<ImageData> images = new ArrayList<>();
        for (String file : imagesCol.split(";")) {
            String lower = file.toLowerCase();
            try {
                images.add(new ImageData(Files.readAllBytes(photoDir.resolve(file.trim())),
                        lower.endsWith(".png") ? "image/png" : "image/jpeg"));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return images;
    }

    // 순서를 지키며 병렬 실행. 50건마다 진행 상황 출력
    private <I, O> List<O> runAll(List<I> inputs, Function<I, O> task) throws InterruptedException, ExecutionException {
        List<Future<O>> futures = new ArrayList<>();
        for (I input : inputs) {
            futures.add(pool.submit(() -> task.apply(input)));
        }
        List<O> out = new ArrayList<>();
        for (Future<O> f : futures) {
            out.add(f.get());
            if (out.size() % 50 == 0) {
                System.out.println("  " + out.size() + "/" + inputs.size());
            }
        }
        return out;
    }

    private ReviewVerdict judge(EngineRecord r) {
        return ReviewCalibrationSupport.judge(judgeProvider.get(), bannedListService, scientificByName, r);
    }

    private static String format(int[] c) {
        return c == null ? "-" : c[ReviewDecision.APPROVED.ordinal()] + "/" + c[ReviewDecision.MANUAL.ordinal()]
                + "/" + c[ReviewDecision.REJECTED.ordinal()];
    }
}
