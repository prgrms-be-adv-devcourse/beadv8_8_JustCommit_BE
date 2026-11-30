package com.justcommit.backend.product.review.domain;

import com.justcommit.backend.product.banned.domain.BannedTextMatcher;
import com.justcommit.backend.product.banned.domain.ScientificNameMatcher;
import com.justcommit.backend.product.review.domain.enums.ManualReason;
import com.justcommit.backend.product.review.domain.enums.RejectReason;

import java.util.List;
import java.util.Set;
import java.util.function.Function;

// 「결과별 처리」 표 (docs/flows/image-review.md). 위에서부터 처음 해당하는 줄에서 정해진다
// 외부 API 결과(moderation · plant)가 null이면 그 API가 재시도 후에도 실패했거나 응답을 해석하지 못한 것
// → 외부 결과 없이도 정할 수 있는 반려(유해 · 금지어)까지만 보고 관리자 확인. 장애로 자동 통과 · 자동 반려하지 않음
public final class ReviewJudge {

    public static final double BANNED_CONFIDENCE = 0.7;   // 1순위 금지 품종을 바로 반려하는 확신도
    public static final double MIN_CONFIDENCE = 0.3;      // 이보다 낮은 후보는 믿지 않음
    public static final double LOWER_BANNED_CONFIDENCE = 0.1;   // 2 · 3순위 금지 후보를 의심하는 최소 확신도
    public static final double LOWER_MATCH_CONFIDENCE = 0.1;    // 2 · 3순위 후보로 판매자 품종을 인정하는 최소 확신도

    // 천남성과(Araceae) 속 (#704). 판매자 품종과 1순위가 둘 다 여기 있으면 품종 불일치 대신 통과
    // 11/29 실측: 몬스테라 → 스킨답서스 · 필로덴드론, 알로카시아 → 싱고니움 · 칼라디움 등 25건이 Haiku가 같은 과 안에서 헷갈린 것
    // 금지 목록에 천남성과 속이 없어 위장 신규 통과 0. 같은 과 전체로 넓히면 난초과 위장 3건이 통과해 이 과만 둠
    // 금지 목록에 천남성과 속(예: 천남성 Arisaema)이 들어오면 이 규칙을 다시 볼 것
    static final Set<String> ARACEAE_GENERA = Set.of(
            "monstera", "epipremnum", "philodendron", "thaumatophyllum", "alocasia", "colocasia", "syngonium",
            "caladium", "anthurium", "spathiphyllum", "zamioculcas", "aglaonema", "dieffenbachia", "scindapsus",
            "rhaphidophora", "xanthosoma");

    private final Function<String, ScientificNameMatcher.Match> bannedLookup;   // 학명 → 금지 목록 대조
    private final SpeciesMatcher speciesMatcher;

    public ReviewJudge(Function<String, ScientificNameMatcher.Match> bannedLookup, SpeciesMatcher speciesMatcher) {
        this.bannedLookup = bannedLookup;
        this.speciesMatcher = speciesMatcher;
    }

    // 사진 검수 (등록 · 사진이나 품종 수정)
    public ReviewVerdict judge(ModerationResult moderation, PlantIdentification plant,
                               BannedTextMatcher.Match text, SellerSpecies seller) {
        // 1 · 2) 유해 사진 · 글
        if (moderation != null && moderation.imageFlagged()) {
            return ReviewVerdict.reject(RejectReason.HARMFUL_IMAGE, null);
        }
        if (moderation != null && moderation.textFlagged()) {
            return ReviewVerdict.reject(RejectReason.INAPPROPRIATE_TEXT, null);
        }
        if (plant != null) {
            // 3) 식물이 아님
            if (!plant.plant()) {
                return ReviewVerdict.reject(RejectReason.NOT_PLANT, null);
            }
            // 4) 씨앗 · 삽수 · 구근
            if (plant.saleForm() != null && plant.saleForm().isProhibited()) {
                return ReviewVerdict.reject(RejectReason.PROHIBITED_FORM, plant.saleForm().name());
            }
            // 5) 1순위가 금지 품종, 확신도 0.7 이상 (판매자가 고른 품종과 같은 속이면 반려하지 않고 7줄 금지 의심으로)
            Candidate top = top(plant);
            if (top != null && top.confidence() >= BANNED_CONFIDENCE && !sameGenusAsSeller(top, seller)) {
                ScientificNameMatcher.Match match = bannedLookup.apply(top.scientificName());
                if (match.result() == ScientificNameMatcher.Result.BANNED) {
                    return ReviewVerdict.reject(RejectReason.BANNED_SPECIES, match.koreanName());
                }
            }
        }
        // 6) 제목 · 설명에 금지어
        if (text.result() == BannedTextMatcher.Result.BANNED) {
            return ReviewVerdict.reject(RejectReason.BANNED_SPECIES, text.word());
        }
        // 12) 외부 API 오류 · 해석 불가 (여기서부터는 엔진 결과가 있어야 정할 수 있음)
        if (moderation == null || plant == null) {
            return ReviewVerdict.manual(ManualReason.ENGINE_ERROR, null);
        }
        // 7) 금지 의심 · 관리자 확인 단어
        String suspected = suspectedBanned(plant.candidates());
        if (suspected != null) {
            return ReviewVerdict.manual(ManualReason.BANNED_SUSPECTED, suspected);
        }
        if (text.result() == BannedTextMatcher.Result.REVIEW) {
            return ReviewVerdict.manual(ManualReason.REVIEW_KEYWORD, text.word());
        }
        // 8) "기타" 품종
        if (seller.other()) {
            return ReviewVerdict.manual(ManualReason.OTHER_SPECIES, null);
        }
        // 9) 후보 없음 · 1순위 0.3 미만
        Candidate top = top(plant);
        if (top == null || top.confidence() < MIN_CONFIDENCE) {
            return ReviewVerdict.manual(ManualReason.LOW_CONFIDENCE, null);
        }
        // 10 · 11) 품종 일치(1순위, 또는 2 · 3순위 0.1 이상) → 통과, 불일치 → 관리자 확인
        if (speciesMatcher.matches(top, seller.scientificName()) || sellerInLowerCandidates(plant, seller)
                || bothAraceae(top, seller)) {
            return ReviewVerdict.approve();
        }
        return ReviewVerdict.manual(ManualReason.SPECIES_MISMATCH, top.scientificName());
    }

    // 글만 수정: 글 유해 검사 · 금지어 대조만 (moderationTextFlagged가 null이면 Moderation 실패)
    public ReviewVerdict judgeText(Boolean moderationTextFlagged, BannedTextMatcher.Match text) {
        if (Boolean.TRUE.equals(moderationTextFlagged)) {
            return ReviewVerdict.reject(RejectReason.INAPPROPRIATE_TEXT, null);
        }
        if (text.result() == BannedTextMatcher.Result.BANNED) {
            return ReviewVerdict.reject(RejectReason.BANNED_SPECIES, text.word());
        }
        if (moderationTextFlagged == null) {
            return ReviewVerdict.manual(ManualReason.ENGINE_ERROR, null);
        }
        if (text.result() == BannedTextMatcher.Result.REVIEW) {
            return ReviewVerdict.manual(ManualReason.REVIEW_KEYWORD, text.word());
        }
        return ReviewVerdict.approve();
    }

    // 7줄의 금지 의심: 1순위 금지인데 0.7 미만(0.7 이상은 5줄에서 반려됨) · 2 · 3순위 금지(확신도 0.1 이상)
    // 2 · 3순위 0.1: 11/13 실측에서 위장 등록 3건(나도풍란 → 호접란, 파초일엽 → 아스플레니움)이 금지 품종을 0.10~0.25로만 넣고 통과됨.
    // 11/14 실판매 실측(심폴 631건)에서는 Haiku가 호접란 사진에 나도풍란을 0.03~0.08로 습관처럼 붙여 정상 상품이 관리자 확인으로 몰림
    // → 0.1 미만은 무시. 두 실측 모두 금지 · 위장 상품 통과 0건
    // · 변종만 금지인데 후보가 종까지만 일치. 걸린 금지 품종의 한글 이름을 돌려줌
    private String suspectedBanned(List<Candidate> candidates) {
        for (int i = 0; i < candidates.size(); i++) {
            Candidate c = candidates.get(i);
            if (i > 0 && c.confidence() < LOWER_BANNED_CONFIDENCE) {
                continue;
            }
            ScientificNameMatcher.Match match = bannedLookup.apply(c.scientificName());
            if (match.result() != ScientificNameMatcher.Result.NONE) {
                return match.koreanName();
            }
        }
        return null;
    }

    // 2 · 3순위 후보(확신도 0.1 이상)가 판매자 품종과 속까지 같은지
    // 11/27 실판매 실측(#677): 품종 불일치 63건 중 15건은 판매자 품종이 2 · 3순위에 있었고, 그중 0.1 미만(0.04~0.08)은
    // 금지 후보처럼 습관적으로 붙인 것이라 인정하지 않음. 금지 후보는 7줄에서 먼저 걸러지므로 여기까지 오면 금지 의심은 없음
    private boolean sellerInLowerCandidates(PlantIdentification plant, SellerSpecies seller) {
        List<Candidate> candidates = plant.candidates();
        for (int i = 1; i < candidates.size(); i++) {
            Candidate c = candidates.get(i);
            if (c.confidence() >= LOWER_MATCH_CONFIDENCE && speciesMatcher.matches(c, seller.scientificName())) {
                return true;
            }
        }
        return false;
    }

    // 판매자 품종과 1순위가 둘 다 천남성과인지 (#704). 금지 후보는 7줄에서 먼저 걸러짐
    private static boolean bothAraceae(Candidate top, SellerSpecies seller) {
        String sellerGenus = SpeciesMatcher.genus(seller.scientificName());
        String topGenus = SpeciesMatcher.genus(top.scientificName());
        return sellerGenus != null && topGenus != null   // Set.of는 null을 물으면 예외
                && ARACEAE_GENERA.contains(sellerGenus) && ARACEAE_GENERA.contains(topGenus);
    }

    // 1순위 금지 품종이 판매자가 고른 품종과 같은 속인지 (「기타」면 아님)
    // 11/14 실판매 실측: Haiku가 덴드로비움 교배종을 석곡(D. moniliforme), 아비스를 파초일엽(A. antiquum)으로 0.8 안팎에 답해
    // 합법 상품 19건이 반려됨. 같은 속 안의 금지 · 합법은 사진으로 가르기 어려워 사람이 봄. 진짜 금지 9건이 반려 → 관리자 확인
    private static boolean sameGenusAsSeller(Candidate top, SellerSpecies seller) {
        if (seller.other()) {
            return false;
        }
        String sellerGenus = SpeciesMatcher.genus(seller.scientificName());
        return sellerGenus != null && sellerGenus.equals(SpeciesMatcher.genus(top.scientificName()));
    }

    private static Candidate top(PlantIdentification plant) {
        return plant.candidates().isEmpty() ? null : plant.candidates().get(0);
    }
}
