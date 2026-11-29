package com.justcommit.backend.ai.chatbot.presentation;

import com.justcommit.backend.ai.chatbot.application.ChatbotErrorCode;
import com.justcommit.backend.ai.chatbot.application.ChatbotService;
import com.justcommit.backend.ai.chatbot.application.ChatbotService.PreparedTurn;
import com.justcommit.backend.common.exception.BusinessException;
import com.justcommit.backend.common.response.ApiResponse;
import com.justcommit.backend.common.security.AuthMember;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

// 챗봇 외부 API (로그인 필요). Gateway /api/v1/chatbot/** → ai, 응답 20초 · 회원당 요청 수 제한 (#297)
@RestController
@RequestMapping("/api/v1/chatbot")
public class ChatbotController {

    private final ChatbotService chatbotService;
    private final SimpleAsyncTaskExecutor streamExecutor;
    private final Duration streamTimeout;

    /**
     * 스트림 스레드: 답변 하나가 LLM 응답을 기다리며 수 초 동안 스레드를 붙잡으므로 가상 스레드로 돌리고 동시 스트림 수에 상한을 둔다.
     * 상한을 넘으면 기다리지 않고 503 CHATBOT_UNAVAILABLE. 빈으로 등록하지 않는다
     * (Executor 빈이 생기면 Spring Boot 기본 applicationTaskExecutor가 만들어지지 않을 수 있음)
     */
    public ChatbotController(
            ChatbotService chatbotService,
            @Value("${custom.chatbot.stream.timeout:30s}") Duration streamTimeout,
            @Value("${custom.chatbot.stream.max-concurrent:50}") int maxConcurrent) {
        this.chatbotService = chatbotService;
        this.streamTimeout = streamTimeout;
        this.streamExecutor = new SimpleAsyncTaskExecutor("chatbot-stream-");
        streamExecutor.setVirtualThreads(true);
        streamExecutor.setConcurrencyLimit(maxConcurrent);
        streamExecutor.setRejectTasksWhenLimitReached(true);
    }

    @PostMapping("/messages")
    public ApiResponse<ChatbotMessageResponse> send(
            @AuthenticationPrincipal AuthMember member,
            @Valid @RequestBody ChatbotMessageRequest request) {
        return ApiResponse.ok("챗봇이 답했습니다.", ChatbotMessageResponse.from(
                chatbotService.send(member.memberId(), request.conversationId(), request.message())));
    }

    /**
     * 답변 스트리밍 (#635, SSE). 검색까지는 이 요청 스레드에서 끝내므로 400 · 401 · 403 · 404 · 503은 기존 API와 같은
     * ApiResponse 에러 응답이다. 그 뒤에 200 text/event-stream으로 products → delta… → done(또는 error)을 보낸다.
     * 응답 전체 제한은 stream.timeout (Gateway 20초는 응답 헤더까지만 재므로 여기서 끝을 정함)
     */
    @PostMapping("/messages/stream")
    public SseEmitter stream(
            @AuthenticationPrincipal AuthMember member,
            @Valid @RequestBody ChatbotMessageRequest request,
            HttpServletResponse response) {
        PreparedTurn turn = chatbotService.prepareStream(member.memberId(), request.conversationId(), request.message());

        SseEmitter emitter = new SseEmitter(streamTimeout.toMillis());
        // 운영 Nginx가 /api/를 모아 두지 않게 (notification 구독과 같은 헤더)
        response.setHeader("X-Accel-Buffering", "no");
        response.setHeader("Cache-Control", "no-cache");
        SseChatStreamSink sink = new SseChatStreamSink(emitter);
        sink.products(turn.result());
        try {
            streamExecutor.execute(() -> {
                try {
                    chatbotService.stream(turn, sink);
                } finally {
                    sink.complete();
                }
            });
        } catch (TaskRejectedException e) {
            chatbotService.rejectStream(turn);
            throw new BusinessException(ChatbotErrorCode.CHATBOT_UNAVAILABLE);
        }
        return emitter;
    }
}
