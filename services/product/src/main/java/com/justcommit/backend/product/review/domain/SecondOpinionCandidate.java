package com.justcommit.backend.product.review.domain;

// 품종 불일치 2차 확인 엔진(Pl@ntNet)이 답한 후보 하나 (학명 · 점수 0~1, 점수 높은 순, #704)
public record SecondOpinionCandidate(String scientificName, double score) {
}
