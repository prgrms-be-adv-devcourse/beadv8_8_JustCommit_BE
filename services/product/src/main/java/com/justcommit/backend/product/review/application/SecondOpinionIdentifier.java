package com.justcommit.backend.product.review.application;

import com.justcommit.backend.product.image.application.ImageData;
import com.justcommit.backend.product.review.domain.SecondOpinionCandidate;

import java.util.List;

// 품종 불일치 2차 확인 엔진 (Pl@ntNet, #704). Haiku 판정이 SPECIES_MISMATCH일 때만 부름
// 실패하면 ReviewEngineException. 호출하는 쪽은 실패해도 관리자 확인 그대로 둠 (재처리 안 함)
public interface SecondOpinionIdentifier {

    // 후보를 점수 높은 순으로. 식물이 아니거나 후보가 없으면 빈 목록
    List<SecondOpinionCandidate> identify(List<ImageData> images);

    // API 키가 있는지 (PLANTNET_API_KEY). 없으면 2차 확인을 건너뜀
    boolean isConfigured();
}
