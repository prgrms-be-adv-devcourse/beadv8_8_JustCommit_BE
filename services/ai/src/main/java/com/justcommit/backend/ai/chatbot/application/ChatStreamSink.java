package com.justcommit.backend.ai.chatbot.application;

import com.justcommit.backend.ai.chatbot.application.ChatbotService.ChatReply;

/**
 * 스트리밍 답변을 받는 쪽 (#635, 표현 계층의 SSE). 보내지 못하면(클라이언트가 연결을 끊음 · 응답 시간 초과)
 * {@link ClientDisconnectedException}을 던진다 → 서비스가 LLM 호출을 멈추고 대화를 저장하지 않는다
 */
public interface ChatStreamSink {

    /** LLM 답변 조각 (마크다운 강조를 지운 글) */
    void delta(String text);

    /** 대화 기록을 저장한 뒤: 최종 답변 · 상품 카드 · 저장한 답변 메시지 ID */
    void done(ChatReply reply, long messageId);

    /** 스트림을 시작한 뒤 생긴 서버 오류 (저장 실패 등). 이미 200을 보냈으므로 상태 코드 대신 이벤트로 알린다 */
    void error(ChatbotErrorCode code);

    class ClientDisconnectedException extends RuntimeException {
        public ClientDisconnectedException(Throwable cause) {
            super("챗봇 스트림 클라이언트 연결 끊김", cause);
        }
    }
}
