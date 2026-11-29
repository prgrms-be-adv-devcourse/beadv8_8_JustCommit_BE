package com.justcommit.backend.ai.search.application;

import com.justcommit.backend.ai.search.infrastructure.SpeciesSearchQueryRepository;
import com.justcommit.backend.ai.search.infrastructure.SpeciesSearchQueryRepository.SimilarSpecies;
import com.justcommit.backend.ai.search.infrastructure.SpeciesSearchQueryRepository.SpeciesName;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * 품종 이름 일치 우선 (#612, docs/flows/search-recommend.md 「품종 의미 검색」).
 * 질문에 품종명 · 유통명 · 학명이 들어 있으면 그 품종을 벡터 유사도보다 앞에 둔다.
 * 품종 문서가 같은 양식이라 유사도 차이가 작아(0.38 ~ 0.42) 「몬스테라 키우기 쉬워?」에서도 몬스테라가 1위가 아닐 수 있어서다.
 *
 * <p>비교는 공백 · 따옴표를 지우고 소문자로 한다(「떡갈잎고무나무」 = 「떡갈잎 고무나무」).
 * 2자 이름(자란 · 호야 · 동백 …)은 다른 말 안에 들어 있기 쉬워 띄어 쓴 낱말이 그 이름이거나 이름 + 조사 한 글자일 때만 맞은 것으로 본다.
 * 여러 품종이 맞으면 더 긴 이름이 맞은 품종을 앞에 두고, 맞은 이름이 다른 품종의 맞은 이름 안에 들어 있으면 뺀다
 * (「벤자민고무나무 '킹'」을 물으면 「벤자민고무나무」는 이름 일치로 치지 않음).
 *
 * <p>품종 프로필은 Flyway 시드(V3)로만 바뀌므로 처음 쓸 때 한 번 읽어 둔다. 임베딩 호출은 늘지 않는다.
 */
@Component
public class SpeciesNameMatcher {

    private static final int MIN_TERM_LENGTH = 2;
    private static final Pattern IGNORED = Pattern.compile("[\\s'‘’\"`]");
    // 「(추천 유통명 : 떡갈잎고무나무)」 → 「, 떡갈잎고무나무」
    private static final Pattern RECOMMENDED = Pattern.compile("\\(\\s*추천\\s*유통명\\s*:?");
    private static final Pattern TRAILING_PUNCTUATION = Pattern.compile("[?!.,~]+$");
    private static final String PARTICLES = "은는이가을를도의에와과랑만";

    private final SpeciesSearchQueryRepository repository;
    private volatile List<Entry> entries;

    public SpeciesNameMatcher(SpeciesSearchQueryRepository repository) {
        this.repository = repository;
    }

    /** 이름 · 유통명 · 학명 중 하나 */
    private record Entry(int speciesId, String term) {
    }

    /**
     * 질문에 이름이 들어 있는 품종 → 맞은 이름 중 가장 긴 것의 길이. 없으면 빈 Map
     */
    public Map<Integer, Integer> match(String query) {
        String normalized = normalize(query);
        if (normalized.length() < MIN_TERM_LENGTH) {
            return Map.of();
        }
        Set<String> tokens = tokens(query);

        Map<Integer, String> best = new HashMap<>();
        for (Entry entry : entries()) {
            String term = entry.term();
            boolean matched = term.length() == MIN_TERM_LENGTH
                    ? tokens.contains(term)
                    : normalized.contains(term);
            if (matched) {
                best.merge(entry.speciesId(), term, (a, b) -> a.length() >= b.length() ? a : b);
            }
        }

        Map<Integer, Integer> result = new HashMap<>();
        best.forEach((speciesId, term) -> {
            boolean insideLonger = best.values().stream()
                    .anyMatch(other -> other.length() > term.length() && other.contains(term));
            if (!insideLonger) {
                result.put(speciesId, term.length());
            }
        });
        return result;
    }

    /**
     * 이름이 맞은 품종을 맞은 이름이 긴 순서로 앞에 두고, 길이가 같거나 이름이 맞지 않은 품종은 유사도 순 그대로
     */
    public static List<SimilarSpecies> prioritize(List<SimilarSpecies> species, Map<Integer, Integer> matched) {
        if (matched.isEmpty()) {
            return species;
        }
        List<SimilarSpecies> sorted = new ArrayList<>(species);
        sorted.sort(Comparator.comparingInt((SimilarSpecies s) -> -matched.getOrDefault(s.speciesId(), 0))
                .thenComparing(Comparator.comparingDouble(SimilarSpecies::similarity).reversed()));
        return sorted;
    }

    private List<Entry> entries() {
        List<Entry> loaded = entries;
        if (loaded == null) {
            loaded = load(repository.findSpeciesNames());
            // 프로필이 아직 없으면(빈 DB) 다음에 다시 읽는다
            if (!loaded.isEmpty()) {
                entries = loaded;
            }
        }
        return loaded;
    }

    static List<Entry> load(List<SpeciesName> names) {
        List<Entry> result = new ArrayList<>();
        for (SpeciesName name : names) {
            Set<String> terms = new LinkedHashSet<>();
            terms.add(normalize(name.name()));
            // 「흰줄무늬달개비(트라데스칸티아)」는 괄호 앞뒤도 따로
            terms.addAll(aliases(name.name()));
            if (name.scientificName() != null) {
                terms.add(normalize(name.scientificName()));
            }
            terms.addAll(aliases(name.distributionName()));
            terms.stream()
                    .filter(term -> term.length() >= MIN_TERM_LENGTH)
                    .forEach(term -> result.add(new Entry(name.speciesId(), term)));
        }
        return List.copyOf(result);
    }

    // 유통명 원문 「가지마루, 가슈말, (추천 유통명: 대만고무나무)」 → [가지마루, 가슈말, 대만고무나무]
    static List<String> aliases(String distributionName) {
        if (distributionName == null || distributionName.isBlank()) {
            return List.of();
        }
        String cleaned = RECOMMENDED.matcher(distributionName).replaceAll(",").replace(")", "").replace("(", ",");
        List<String> result = new ArrayList<>();
        for (String part : cleaned.split(",")) {
            String term = normalize(part);
            if (!term.isEmpty()) {
                result.add(term);
            }
        }
        return result;
    }

    // 띄어 쓴 낱말과 「낱말 - 조사 한 글자」 (2자 이름 비교용)
    private static Set<String> tokens(String query) {
        Set<String> tokens = new LinkedHashSet<>();
        for (String raw : query.strip().split("\\s+")) {
            String token = normalize(TRAILING_PUNCTUATION.matcher(raw).replaceAll(""));
            tokens.add(token);
            if (token.length() == MIN_TERM_LENGTH + 1 && PARTICLES.indexOf(token.charAt(MIN_TERM_LENGTH)) >= 0) {
                tokens.add(token.substring(0, MIN_TERM_LENGTH));
            }
        }
        return tokens;
    }

    static String normalize(String text) {
        return text == null ? "" : IGNORED.matcher(text).replaceAll("").toLowerCase(Locale.ROOT);
    }
}
