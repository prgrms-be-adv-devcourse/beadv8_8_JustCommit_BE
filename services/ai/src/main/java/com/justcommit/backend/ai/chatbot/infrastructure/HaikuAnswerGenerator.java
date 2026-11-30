package com.justcommit.backend.ai.chatbot.infrastructure;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.RequestOptions;
import com.anthropic.core.http.StreamResponse;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.RawMessageStreamEvent;
import com.anthropic.models.messages.StopReason;
import com.justcommit.backend.ai.chatbot.application.AnswerGenerator;
import com.justcommit.backend.ai.chatbot.application.ChatPrompt;
import com.justcommit.backend.ai.chatbot.application.ChatTurn;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 답변 생성: Claude Haiku 5.5 (product 사진 검수 HaikuPlantIdentifier와 같은 SDK · 모델 · 키, ADR 0031).
 * 재시도 없이 한 번만 부른다: Gateway 응답 20초 안에 임베딩(최대 3초) + LLM(timeout)이 끝나야 함.
 * 실패 · 거절 · 잘린 응답은 예외 → 서비스가 고정 문장 + 상품 카드로 답한다.
 * 스트리밍(#635)은 같은 요청을 createStreaming으로 보내고 글 조각(text delta)만 넘긴다. 생각(thinking) 조각은 넘기지 않는다.
 * 스트리밍 제한 시간은 따로(stream-timeout): 첫 조각 뒤에도 글이 이어지는 동안 기다려야 해서 전체 응답보다 길게 둔다.
 */
@Component
public class HaikuAnswerGenerator implements AnswerGenerator {

    static final String MODEL = "claude-haiku-5-5";
    // Haiku 5.5는 생각(adaptive thinking)이 기본으로 켜져 있고 생각 토큰도 max_tokens에 들어감 → 한도는 넉넉히, 깊이는 LOW
    static final long MAX_TOKENS = 4096;

    private final AnthropicClient client;   // 키가 없으면 null (로컬 · 테스트에서 앱은 뜨고 답변만 고정 문장)
    private final RequestOptions streamOptions;

    @Autowired
    public HaikuAnswerGenerator(
            @Value("${custom.chatbot.anthropic.api-key:}") String apiKey,
            @Value("${custom.chatbot.anthropic.timeout:10s}") Duration timeout,
            @Value("${custom.chatbot.anthropic.stream-timeout:15s}") Duration streamTimeout) {
        this(StringUtils.hasText(apiKey)
                ? AnthropicOkHttpClient.builder().apiKey(apiKey).maxRetries(0).timeout(timeout).build()
                : null, streamTimeout);
    }

    HaikuAnswerGenerator(AnthropicClient client, Duration streamTimeout) {
        this.client = client;
        this.streamOptions = RequestOptions.builder().timeout(streamTimeout).build();
    }

    @Override
    public boolean isConfigured() {
        return client != null;
    }

    @Override
    public String answer(ChatPrompt prompt) {
        if (client == null) {
            throw new IllegalStateException("ANTHROPIC_API_KEY가 없어 답변을 만들 수 없음");
        }
        Message message = client.messages().create(request(prompt));
        if (message.stopReason().map(r -> !r.equals(StopReason.END_TURN)).orElse(true)) {
            throw new IllegalStateException("Haiku 응답이 끝나지 않음: " + message.stopReason().orElse(null));
        }
        String text = message.content().stream()
                .flatMap(block -> block.text().stream())
                .map(t -> t.text())
                .collect(Collectors.joining()).strip();
        if (text.isEmpty()) {
            throw new IllegalStateException("Haiku 응답에 글이 없음");
        }
        return text;
    }

    @Override
    public String stream(ChatPrompt prompt, Consumer<String> onDelta, Runnable onEvent) {
        if (client == null) {
            throw new IllegalStateException("ANTHROPIC_API_KEY가 없어 답변을 만들 수 없음");
        }
        StringBuilder text = new StringBuilder();
        AtomicReference<StopReason> stopReason = new AtomicReference<>();
        // try-with-resources: onDelta · onEvent가 던지면(클라이언트 연결 끊김) 스트림을 닫아 생성을 멈춘다
        try (StreamResponse<RawMessageStreamEvent> response = client.messages().createStreaming(request(prompt), streamOptions)) {
            response.stream().forEach(event -> {
                // 생각 조각 · ping처럼 글이 없는 이벤트에서도 연결 확인 (첫 글 전 · 마지막 글 뒤)
                onEvent.run();
                event.contentBlockDelta()
                        .flatMap(delta -> delta.delta().text())
                        .map(delta -> delta.text())
                        .filter(delta -> !delta.isEmpty())
                        .ifPresent(delta -> {
                            text.append(delta);
                            onDelta.accept(delta);
                        });
                event.messageDelta()
                        .flatMap(delta -> delta.delta().stopReason())
                        .ifPresent(stopReason::set);
            });
        }
        if (!StopReason.END_TURN.equals(stopReason.get())) {
            throw new IllegalStateException("Haiku 응답이 끝나지 않음: " + stopReason.get());
        }
        String answer = text.toString().strip();
        if (answer.isEmpty()) {
            throw new IllegalStateException("Haiku 응답에 글이 없음");
        }
        return answer;
    }

    static MessageCreateParams request(ChatPrompt prompt) {
        MessageCreateParams.Builder builder = MessageCreateParams.builder()
                .model(MODEL)
                .maxTokens(MAX_TOKENS)
                .system(prompt.system())
                .outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.LOW).build());
        for (ChatTurn turn : prompt.history()) {
            if (turn.role() == ChatTurn.Role.USER) {
                builder.addUserMessage(turn.content());
            } else {
                builder.addAssistantMessage(turn.content());
            }
        }
        return builder.addUserMessage(prompt.userMessage()).build();
    }
}
