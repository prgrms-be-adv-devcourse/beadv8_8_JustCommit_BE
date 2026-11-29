package com.justcommit.backend.ai.search.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.justcommit.backend.ai.search.infrastructure.SpeciesSearchQueryRepository;
import com.justcommit.backend.ai.search.infrastructure.SpeciesSearchQueryRepository.SimilarSpecies;
import com.justcommit.backend.ai.search.infrastructure.SpeciesSearchQueryRepository.SpeciesName;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

// 품종 이름 일치 우선 (#612). 이름 · 학명 · 유통명은 Flyway 시드(V3) 원문 그대로
class SpeciesNameMatcherTest {

    private final SpeciesSearchQueryRepository repository = mock(SpeciesSearchQueryRepository.class);
    private final SpeciesNameMatcher matcher = new SpeciesNameMatcher(repository);

    @BeforeEach
    void setUp() {
        given(repository.findSpeciesNames()).willReturn(List.of(
                new SpeciesName(3, "골드크레스트 '윌마'", "Cupressus macrocarpa 'Wilma'", "율마, 골드크리스터 (추천 유통명: 윌마)"),
                new SpeciesName(14, "금전수", "Zamioculcas zamiifolia", "자미오쿨카스, 돈나무 (추천 유통명: 금전수)"),
                new SpeciesName(31, "돈나무", "Pittosporum tobira", "돈나무"),
                new SpeciesName(50, "떡갈잎 고무나무", "Ficus lyrata", "떡갈나무, 떡깔나무 (추천 유통명 : 떡갈잎고무나무)"),
                new SpeciesName(62, "몬스테라", "Monstera deliciosa", "몬스테라"),
                new SpeciesName(82, "벤자민고무나무", "Ficus benjamina", "벤자민고무나무"),
                new SpeciesName(83, "벤자민고무나무 '킹'", "Ficus benjamina 'King'", "킹벤자민고무나무"),
                new SpeciesName(149, "자란", "Bletilla striata", "자란"),
                new SpeciesName(216, "흰줄무늬달개비(트라데스칸티아)", null, null)));
    }

    @Test
    @DisplayName("질문에 품종명이 있으면 그 품종, 없으면 빈 Map")
    void matchesSpeciesName() {
        assertThat(matcher.match("몬스테라 키우기 쉬워?")).containsOnlyKeys(62);
        assertThat(matcher.match("잎이 크게 갈라진 식물")).isEmpty();
    }

    @Test
    @DisplayName("공백 · 따옴표 · 대소문자는 무시하고, 학명 · 유통명 · 괄호 안 이름도 맞춘다")
    void matchesNormalizedAliases() {
        assertThat(matcher.match("떡갈잎고무나무 물주기")).containsOnlyKeys(50);
        assertThat(matcher.match("떡갈나무 잎이 처져요")).containsOnlyKeys(50);
        assertThat(matcher.match("monstera deliciosa 분갈이")).containsOnlyKeys(62);
        assertThat(matcher.match("자미오쿨카스 햇빛")).containsOnlyKeys(14);
        assertThat(matcher.match("트라데스칸티아 번식")).containsOnlyKeys(216);
    }

    @Test
    @DisplayName("더 긴 이름이 맞으면 그 안에 들어 있는 짧은 이름의 품종은 뺀다")
    void prefersMoreSpecificName() {
        assertThat(matcher.match("벤자민고무나무 '킹' 물주기")).containsOnlyKeys(83);
        assertThat(matcher.match("벤자민고무나무 물주기")).containsOnlyKeys(82);
    }

    @Test
    @DisplayName("같은 이름을 쓰는 품종이 여럿이면 모두 (순서는 유사도)")
    void keepsSameLengthMatches() {
        assertThat(matcher.match("돈나무 선물")).containsOnlyKeys(14, 31);
    }

    @Test
    @DisplayName("2자 이름은 띄어 쓴 낱말이 그 이름이거나 이름 + 조사 한 글자일 때만")
    void shortNameNeedsWholeWord() {
        assertThat(matcher.match("자란 키우기")).containsOnlyKeys(149);
        assertThat(matcher.match("자란은 어디에 둬요?")).containsOnlyKeys(149);
        assertThat(matcher.match("율마 물주기")).containsOnlyKeys(3);
        assertThat(matcher.match("잘 자란다는 식물")).isEmpty();
    }

    @Test
    @DisplayName("이름 목록은 처음 한 번만 읽는다")
    void loadsNamesOnce() {
        matcher.match("몬스테라");
        matcher.match("자란 키우기");

        verify(repository, times(1)).findSpeciesNames();
    }

    @Test
    @DisplayName("이름이 맞은 품종을 맞은 이름이 긴 순서로 앞에, 나머지는 유사도 순 그대로")
    void prioritizesMatchedSpecies() {
        List<SimilarSpecies> species = List.of(
                new SimilarSpecies(1, "가", 0.5), new SimilarSpecies(2, "나", 0.4), new SimilarSpecies(3, "다", 0.2));

        assertThat(SpeciesNameMatcher.prioritize(species, Map.of(3, 4, 2, 3)))
                .extracting(SimilarSpecies::speciesId).containsExactly(3, 2, 1);
        assertThat(SpeciesNameMatcher.prioritize(species, Map.of()))
                .extracting(SimilarSpecies::speciesId).containsExactly(1, 2, 3);
    }
}
