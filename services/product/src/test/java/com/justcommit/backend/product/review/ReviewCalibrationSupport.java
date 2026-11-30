package com.justcommit.backend.product.review;

import com.justcommit.backend.product.banned.application.BannedListService;
import com.justcommit.backend.product.review.domain.Candidate;
import com.justcommit.backend.product.review.domain.ModerationResult;
import com.justcommit.backend.product.review.domain.PlantIdentification;
import com.justcommit.backend.product.review.domain.ReviewJudge;
import com.justcommit.backend.product.review.domain.ReviewVerdict;
import com.justcommit.backend.product.review.domain.SellerSpecies;
import com.justcommit.backend.product.review.domain.enums.SaleForm;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;

// 실측(LiveReviewCalibrationTest) · 재판정(ReviewReplayTest) 공용
// 엔진 결과 한 건을 JSON 한 줄로 저장해 두고, 판정 규칙을 바꿀 때는 저장된 결과로 다시 판정만 함 (외부 API 재호출 없음)
public final class ReviewCalibrationSupport {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private ReviewCalibrationSupport() {
    }

    // 사진 한 건의 엔진 결과. engineError면 엔진 결과(imageFlagged ~ candidates)는 없음
    // group = 실험 묶음(market · banned · disguise · lookalike …), expected = 기대 결과(| 로 여러 개)
    public record EngineRecord(String images, String group, String species, String expected, String title,
                        boolean engineError, String error,
                        boolean imageFlagged, boolean textFlagged,
                        boolean plant, String saleForm, List<CandidateRecord> candidates) {

        public static EngineRecord error(String images, String group, String species, String expected, String title,
                                  String error) {
            return new EngineRecord(images, group, species, expected, title, true, error,
                    false, false, false, null, List.of());
        }

        public static EngineRecord of(String images, String group, String species, String expected, String title,
                               boolean imageFlagged, boolean textFlagged, PlantIdentification plant) {
            return new EngineRecord(images, group, species, expected, title, false, null, imageFlagged, textFlagged,
                    plant.plant(), plant.saleForm() == null ? null : plant.saleForm().name(),
                    plant.candidates().stream()
                            .map(c -> new CandidateRecord(c.scientificName(), c.koreanName(), c.confidence()))
                            .toList());
        }

        public EngineRecord withoutTitle() {
            return new EngineRecord(images, group, species, expected, "", engineError, error, imageFlagged, false,
                    plant, saleForm, candidates);
        }

        ModerationResult moderation() {
            return engineError ? null : new ModerationResult(imageFlagged, textFlagged);
        }

        PlantIdentification plantIdentification() {
            if (engineError) {
                return null;
            }
            return new PlantIdentification(plant, saleForm == null ? null : SaleForm.valueOf(saleForm),
                    candidates.stream().map(c -> new Candidate(c.scientificName(), c.koreanName(), c.confidence()))
                            .toList());
        }
    }

    public record CandidateRecord(String scientificName, String koreanName, double confidence) {
    }

    public static void writeRecords(Path path, List<EngineRecord> records) throws IOException {
        Files.createDirectories(path.toAbsolutePath().getParent());
        Files.write(path, records.stream().map(JSON::writeValueAsString).toList(), StandardCharsets.UTF_8);
    }

    public static List<EngineRecord> readRecords(Path path) throws IOException {
        return Files.readAllLines(path, StandardCharsets.UTF_8).stream()
                .filter(line -> !line.isBlank())
                .map(line -> JSON.readValue(line, EngineRecord.class))
                .toList();
    }

    // 실제 서비스와 같은 판정. 엔진 오류는 엔진 결과 없이 판정 (금지어 반려 · 아니면 ENGINE_ERROR 관리자 확인)
    public static ReviewVerdict judge(ReviewJudge judge, BannedListService banned, Map<String, String> scientificByName,
                               EngineRecord r) {
        // 한글 품종 이름이면 학명으로 바꾸고, 아니면 학명으로 그대로 씀 (실험 라벨은 학명)
        SellerSpecies seller = "기타".equals(r.species()) || "OTHER".equalsIgnoreCase(r.species())
                ? SellerSpecies.otherSpecies()
                : SellerSpecies.of(scientificByName.getOrDefault(r.species(), r.species()));
        return judge.judge(r.moderation(), r.plantIdentification(), banned.matchText(r.title(), ""), seller);
    }

    // 사진별 CSV + 묶음별 결과 · 사유 요약을 콘솔에 출력
    public static void report(String heading, List<EngineRecord> records, List<ReviewVerdict> verdicts, Path csv)
            throws IOException {
        List<String> out = new ArrayList<>();
        out.add("images,group,species,expected,top1,top1_confidence,top2,top3,plant,sale_form,decision,reason,detail,match");
        int matched = 0;
        // 묶음 → "결과 사유" → 건수
        Map<String, Map<String, Integer>> summary = new TreeMap<>();
        Map<String, Integer> groupTotal = new TreeMap<>();
        for (int i = 0; i < records.size(); i++) {
            EngineRecord r = records.get(i);
            ReviewVerdict v = verdicts.get(i);
            String reason = v.rejectReason() != null ? v.rejectReason().name()
                    : v.manualReason() != null ? v.manualReason().name() : "";
            boolean ok = r.expected().isEmpty() || List.of(r.expected().split("\\|")).contains(v.decision().name());
            if (ok) {
                matched++;
            }
            Function<Integer, CandidateRecord> cand = n -> n < r.candidates().size() ? r.candidates().get(n) : null;
            CandidateRecord top = cand.apply(0);
            out.add(String.join(",", r.images(), r.group(), r.species(), r.expected(),
                    top == null ? "" : top.scientificName(),
                    top == null ? "" : String.format("%.2f", top.confidence()),
                    describe(cand.apply(1)), describe(cand.apply(2)),
                    r.engineError() ? "" : String.valueOf(r.plant()),
                    r.saleForm() == null ? "" : r.saleForm(),
                    v.decision().name(), reason, v.detail() == null ? "" : v.detail().replace(',', ' '),
                    ok ? "O" : "X"));
            String group = r.group().isEmpty() ? "(samples)" : r.group();
            groupTotal.merge(group, 1, Integer::sum);
            Map<String, Integer> byResult = summary.computeIfAbsent(group, g -> new TreeMap<>());
            byResult.merge(v.decision().name(), 1, Integer::sum);
            byResult.merge(v.decision().name() + " " + (reason.isEmpty() ? "-" : reason), 1, Integer::sum);
        }
        Files.createDirectories(csv.toAbsolutePath().getParent());
        Files.write(csv, out, StandardCharsets.UTF_8);

        System.out.println("\n=== " + heading + " (" + matched + "/" + records.size() + " 기대와 일치) ===");
        for (Map.Entry<String, Map<String, Integer>> e : summary.entrySet()) {
            Map<String, Integer> m = e.getValue();
            System.out.printf("[%s] %d건: 통과 %d / 관리자 %d / 반려 %d%n", e.getKey(), groupTotal.get(e.getKey()),
                    m.getOrDefault("APPROVED", 0), m.getOrDefault("MANUAL", 0), m.getOrDefault("REJECTED", 0));
            m.forEach((k, n) -> {
                if (k.contains(" ") && !k.startsWith("APPROVED")) {
                    System.out.printf("    %-32s %d%n", k, n);
                }
            });
        }
        System.out.println("사진별 결과: " + csv.toAbsolutePath());
    }

    private static String describe(CandidateRecord c) {
        return c == null ? "" : c.scientificName() + " " + String.format("%.2f", c.confidence());
    }
}
