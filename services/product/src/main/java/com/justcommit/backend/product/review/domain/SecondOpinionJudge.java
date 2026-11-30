package com.justcommit.backend.product.review.domain;

import com.justcommit.backend.product.banned.domain.ScientificNameMatcher;

import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.function.Predicate;

// 품종 불일치(SPECIES_MISMATCH) 2차 확인 (#704, docs/flows/image-review.md 「판정 규칙 실측」 · ADR 0034)
// Haiku가 판매자 품종과 다른 품종을 1순위로 낸 사진을 Pl@ntNet 후보로 다시 보고, 판매자 품종을 지지할 때만 통과
// 1) Pl@ntNet 1순위의 속 = 판매자 품종의 속
// 2) 판매자 품종의 속에 금지 종이 있으면(새우난초 · 아비스 · 호접란 등) Haiku 판정과 같은 기준을 더함:
//    상위 후보에 금지 종이 없고, 1순위가 종까지 답했으며, 판매자가 종까지 골랐으면 1순위 종도 같아야 함
// 11/29 실측(정상 28 · 제목 없는 위장 10): 1)만이면 위장 4건 통과, 2)의 금지 종 조건만이면 2건(1순위가 판매자와 다른 합법 종),
// 종 일치까지 더해 0건. 점수 하한은 두지 않음(실측 통과 건 중 0.05 안팎도 판매자 품종이 맞았음)
public final class SecondOpinionJudge {

    private final Function<String, ScientificNameMatcher.Match> bannedLookup;   // 학명 → 금지 목록 대조
    private final Predicate<String> genusHasBanned;                             // 학명의 속에 금지 종이 있는지

    public SecondOpinionJudge(Function<String, ScientificNameMatcher.Match> bannedLookup, Predicate<String> genusHasBanned) {
        this.bannedLookup = bannedLookup;
        this.genusHasBanned = genusHasBanned;
    }

    public boolean confirmsSeller(List<SecondOpinionCandidate> candidates, SellerSpecies seller) {
        if (seller == null || seller.other() || seller.scientificName() == null || candidates == null || candidates.isEmpty()) {
            return false;
        }
        SecondOpinionCandidate top = candidates.get(0);
        String sellerGenus = SpeciesMatcher.genus(seller.scientificName());
        if (sellerGenus == null || !sellerGenus.equals(SpeciesMatcher.genus(top.scientificName()))) {
            return false;
        }
        if (!genusHasBanned.test(seller.scientificName())) {
            return true;
        }
        for (SecondOpinionCandidate c : candidates) {
            if (bannedLookup.apply(c.scientificName()).result() != ScientificNameMatcher.Result.NONE) {
                return false;
            }
        }
        String topSpecies = species(top.scientificName());
        if (topSpecies == null) {
            return false;   // 속까지만 답함 → 같은 속의 금지 종인지 알 수 없음
        }
        String sellerSpecies = species(seller.scientificName());
        return sellerSpecies == null || sellerSpecies.equals(topSpecies);
    }

    // "속 종소명" 소문자 (교잡종 기호 · 명명자 무시, 종소명이 없으면 null). 옛 속 이름은 지금 이름으로
    static String species(String scientificName) {
        String genus = SpeciesMatcher.genus(scientificName);
        if (genus == null) {
            return null;
        }
        String[] words = scientificName.replace('×', ' ').trim().split("\\s+");
        boolean seenGenus = false;
        for (String w : words) {
            if (w.isEmpty() || w.equalsIgnoreCase("x")) {
                continue;
            }
            if (!seenGenus) {
                seenGenus = true;
                continue;
            }
            return w.matches("[a-z][a-z-]*") ? genus + " " + w.toLowerCase(Locale.ROOT) : null;
        }
        return null;
    }
}
