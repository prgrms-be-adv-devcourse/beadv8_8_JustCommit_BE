package com.justcommit.backend.product.review.domain;

import com.justcommit.backend.product.banned.domain.ScientificNameMatcher;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

// 품종 불일치 2차 확인 (#704). 사례는 11/29 실측 사진에서 가져옴
class SecondOpinionJudgeTest {

    // 금지 목록 일부: 파초일엽(아비스와 같은 속), 신안새우난초(새우난초와 같은 속), 석곡(덴드로비움과 같은 속)
    private final ScientificNameMatcher banned = new ScientificNameMatcher(List.of(
            new ScientificNameMatcher.Entry("Asplenium antiquum", "Asplenium antiquum", "파초일엽"),
            new ScientificNameMatcher.Entry("Calanthe aristulifera", "Calanthe aristulifera", "신안새우난초"),
            new ScientificNameMatcher.Entry("Dendrobium moniliforme", "Dendrobium moniliforme", "석곡")));

    private final SecondOpinionJudge judge = new SecondOpinionJudge(banned::match, banned::hasEntryInGenus);

    private static SecondOpinionCandidate c(String name, double score) {
        return new SecondOpinionCandidate(name, score);
    }

    @Test
    @DisplayName("금지 종이 없는 속: 1순위 속이 판매자 속이면 통과 (필레아 → Pilea depressa)")
    void sameGenusWithoutBanned() {
        assertThat(judge.confirmsSeller(List.of(c("Pilea depressa", 0.78)), SellerSpecies.of("Pilea peperomioides"))).isTrue();
    }

    @Test
    @DisplayName("1순위 속이 다르면 통과하지 않음")
    void differentGenus() {
        assertThat(judge.confirmsSeller(List.of(c("Euphorbia serpens", 0.23), c("Pilea microphylla", 0.1)),
                SellerSpecies.of("Pilea peperomioides"))).isFalse();
    }

    @Test
    @DisplayName("금지 종이 있는 속 · 판매자가 속만 고름: 1순위가 합법 종이고 후보에 금지 종이 없으면 통과 (새우난초)")
    void bannedGenusLegalSpecies() {
        assertThat(judge.confirmsSeller(List.of(c("Calanthe discolor", 0.97), c("Calanthe sylvatica", 0.01)),
                SellerSpecies.of("Calanthe"))).isTrue();
    }

    @Test
    @DisplayName("금지 종이 있는 속: 후보 어디든 금지 종이 있으면 통과하지 않음 (파초일엽 위장)")
    void bannedSpeciesInCandidates() {
        assertThat(judge.confirmsSeller(List.of(c("Asplenium nidus", 0.53), c("Asplenium antiquum", 0.32)),
                SellerSpecies.of("Asplenium nidus"))).isFalse();
    }

    @Test
    @DisplayName("금지 종이 있는 속 · 판매자가 종까지 고름: 1순위가 다른 합법 종이면 통과하지 않음 (석곡 위장 → D. speciosum)")
    void bannedGenusOtherSpecies() {
        assertThat(judge.confirmsSeller(List.of(c("Dendrobium speciosum", 0.3), c("Dendrobium nobile", 0.01)),
                SellerSpecies.of("Dendrobium phalaenopsis"))).isFalse();
    }

    @Test
    @DisplayName("금지 종이 있는 속: 1순위가 속까지만이면 통과하지 않음")
    void bannedGenusGenusOnlyTop() {
        assertThat(judge.confirmsSeller(List.of(c("Calanthe", 0.6)), SellerSpecies.of("Calanthe"))).isFalse();
    }

    @Test
    @DisplayName("금지 종이 있는 속 · 판매자 종과 같은 종이면 통과 (아비스 → Asplenium nidus)")
    void bannedGenusSameSpecies() {
        assertThat(judge.confirmsSeller(List.of(c("Asplenium nidus", 0.75)), SellerSpecies.of("Asplenium nidus"))).isTrue();
    }

    @Test
    @DisplayName("후보가 없거나 「기타」 품종이면 통과하지 않음")
    void noCandidatesOrOther() {
        assertThat(judge.confirmsSeller(List.of(), SellerSpecies.of("Pilea peperomioides"))).isFalse();
        assertThat(judge.confirmsSeller(List.of(c("Pilea depressa", 0.78)), SellerSpecies.otherSpecies())).isFalse();
    }
}
