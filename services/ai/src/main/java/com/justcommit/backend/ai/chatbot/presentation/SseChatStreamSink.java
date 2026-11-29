package com.justcommit.backend.ai.chatbot.presentation;

import com.justcommit.backend.ai.chatbot.application.ChatSearchResult;
import com.justcommit.backend.ai.chatbot.application.ChatStreamSink;
import com.justcommit.backend.ai.chatbot.application.ChatbotErrorCode;
import com.justcommit.backend.ai.chatbot.application.ChatbotService.ChatReply;
import java.io.IOException;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 챗봇 스트림을 SSE 이벤트로 보낸다 (#635, 이벤트 형식은 {@link ChatbotStreamEvents}).
 * 보내기 실패(연결 끊김 · 이미 끝난 emitter = 응답 시간 초과)는 {@link ChatStreamSink.ClientDisconnectedException}으로 바꾼다
 */
final class SseChatStreamSink implements ChatStreamSink {

    private final SseEmitter emitter;

    SseChatStreamSink(SseEmitter emitter) {
        this.emitter = emitter;
    }

    void products(ChatSearchResult result) {
        send(ChatbotStreamEvents.PRODUCTS, ChatbotStreamEvents.Products.from(result));
    }

    @Override
    public void delta(String text) {
        send(ChatbotStreamEvents.DELTA, new ChatbotStreamEvents.Delta(text));
    }

    @Override
    public void done(ChatReply reply, long messageId) {
        send(ChatbotStreamEvents.DONE, ChatbotStreamEvents.Done.from(reply, messageId));
    }

    @Override
    public void error(ChatbotErrorCode code) {
        send(ChatbotStreamEvents.ERROR, new ChatbotStreamEvents.Error(code.name(), code.getMessage()));
    }

    /** 스트림 스레드가 끝날 때 한 번 (이미 끝났으면 아무 일도 없음) */
    void complete() {
        emitter.complete();
    }

    private void send(String name, Object data) {
        try {
            emitter.send(SseEmitter.event().name(name).data(data, MediaType.APPLICATION_JSON));
        } catch (IOException | IllegalStateException e) {
            throw new ClientDisconnectedException(e);
        }
    }
}
