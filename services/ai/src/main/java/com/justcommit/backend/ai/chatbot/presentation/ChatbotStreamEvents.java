package com.justcommit.backend.ai.chatbot.presentation;

import com.justcommit.backend.ai.chatbot.application.ChatSearchResult;
import com.justcommit.backend.ai.chatbot.application.ChatbotService.ChatReply;
import com.justcommit.backend.ai.chatbot.presentation.ChatbotMessageResponse.ProductCard;
import com.justcommit.backend.ai.chatbot.presentation.ChatbotMessageResponse.SpeciesRef;
import java.util.List;
import java.util.UUID;

/**
 * 챗봇 스트리밍(#635) SSE 이벤트의 data. 이벤트 이름과 순서: products(1번) → delta(0번 이상) → done(1번), 서버 오류면 done 대신 error.
 * 형식 원본: docs/reference/external-apis.md 「chatbot/messages/stream」
 */
final class ChatbotStreamEvents {

    static final String PRODUCTS = "products";
    static final String DELTA = "delta";
    static final String DONE = "done";
    static final String ERROR = "error";

    private ChatbotStreamEvents() {
    }

    /** 검색이 끝나자마자: 질문과 맞는 판매 중 상품 · 근거 품종. 맞는 상품이 없으면 빈 목록(대안 카드는 done에서) */
    record Products(List<ProductCard> products, List<SpeciesRef> species) {
        static Products from(ChatSearchResult result) {
            return new Products(
                    result.products().stream().map(ProductCard::from).toList(),
                    result.species().stream().map(SpeciesRef::from).toList());
        }
    }

    /** 답변 조각 (마크다운 강조를 지운 글). 이어 붙여 보여 준다 */
    record Delta(String text) {
    }

    /**
     * 저장이 끝난 뒤: 기존 POST chatbot/messages 응답과 같은 칸 + 저장한 답변 메시지 ID.
     * answer가 최종 답변이다 (답변 생성이 실패하면 고정 문장, answerGenerated=false) — 화면은 이 글로 바꿔 쓴다.
     * products가 최종 상품 카드다 (답변에 나온 대안 상품 포함)
     */
    record Done(UUID conversationId, long messageId, String answer, boolean answerGenerated,
            List<ProductCard> products, List<SpeciesRef> species) {
        static Done from(ChatReply reply, long messageId) {
            ChatbotMessageResponse response = ChatbotMessageResponse.from(reply);
            return new Done(response.conversationId(), messageId, response.answer(), response.answerGenerated(),
                    response.products(), response.species());
        }
    }

    /** 스트림을 시작한 뒤 생긴 서버 오류. 이미 200을 보냈으므로 ApiResponse 에러 본문의 code · message만 */
    record Error(String code, String message) {
    }
}
