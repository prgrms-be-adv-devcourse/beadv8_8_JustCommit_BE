package com.justcommit.backend.ai.chatbot;

import static com.justcommit.backend.ai.support.ProductEvents.v3;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;

import com.justcommit.backend.ai.chatbot.application.AnswerGenerator;
import com.justcommit.backend.ai.chatbot.application.ChatPrompt;
import com.justcommit.backend.ai.chatbot.application.ChatTurn;
import com.justcommit.backend.ai.chatbot.application.ChatbotService;
import com.justcommit.backend.ai.common.StageTimers;
import com.justcommit.backend.ai.product.infrastructure.messaging.ProductEventListener;
import com.justcommit.backend.ai.search.application.QueryEmbedder;
import com.justcommit.backend.ai.support.KeywordEmbeddingModel;
import com.justcommit.backend.common.security.AuthMember;
import com.justcommit.backend.common.security.JwtVerifier;
import com.justcommit.backend.common.testcontainers.SharedPostgres;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 챗봇 메시지 API (#300 · #302). OpenAI 임베딩은 낱말 기반 스텁, LLM은 가짜 구현.
 * 키워드가 겹치지 않는 질문(「어두운」)으로 의미가 맞는 상품(「그늘」)을 찾고, 판매 중이 아닌 상품은 빼는지 본다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class ChatbotIntegrationTest {

    // 「기타」 품종: 품종 프로필이 없어 상품 문서에 품종 글이 섞이지 않음 (스텁 낱말 판정을 흔들지 않게)
    private static final long OTHER_SPECIES = 218L;
    private static final String MEMBER_A = "token-a";
    private static final String MEMBER_B = "token-b";

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        SharedPostgres.register(registry);
        registry.add("jwt.public-key", () -> "unused");
        registry.add("spring.ai.openai.api-key", () -> "test-key");
        registry.add("spring.kafka.listener.auto-startup", () -> "false");
    }

    @TestConfiguration
    static class StubConfig {
        @Bean
        @Primary
        KeywordEmbeddingModel keywordEmbeddingModel() {
            return new KeywordEmbeddingModel();
        }

        // 질문 임베딩(품종 의미 검색과 같은 QueryEmbedder)도 같은 낱말 스텁으로, 실패 흉내도 같이
        @Bean
        @Primary
        QueryEmbedder keywordQueryEmbedder(KeywordEmbeddingModel model) {
            return (query, scope) -> {
                if (model.failing.get()) {
                    throw new QueryEmbedder.QueryEmbeddingException("임베딩 API 실패 (테스트)", null);
                }
                return model.vectorOf(query);
            };
        }

        @Bean
        @Primary
        FakeAnswerGenerator fakeAnswerGenerator() {
            return new FakeAnswerGenerator();
        }
    }

    // 받은 요청을 남기고, 실패를 흉내 낼 수 있는 LLM
    static class FakeAnswerGenerator implements AnswerGenerator {
        // 스트리밍 조각: 마크다운 강조가 조각 경계에 걸쳐 오는 경우. plainText 하면 answer()와 같은 「그늘 몬스테라를 추천해요.」
        static final List<String> STREAM_CHUNKS = List.of("그늘 몬스테라", "를 *", "*추천*", "*해요.");

        final List<ChatPrompt> prompts = new CopyOnWriteArrayList<>();
        final AtomicBoolean failing = new AtomicBoolean();
        // 첫 조각을 보낸 뒤 실패 (잘린 응답 등)
        final AtomicBoolean failingAfterFirstDelta = new AtomicBoolean();
        // 첫 조각을 보낸 뒤 클라이언트가 끊을 때까지 조각을 계속 보냄 (연결 끊김 테스트)
        final AtomicBoolean endless = new AtomicBoolean();
        // 조각을 다 보낸 뒤 글 없는 이벤트(끝 · ping)만 이어짐: 클라이언트가 마지막 조각 뒤에 끊는 테스트
        final AtomicBoolean trailingEvents = new AtomicBoolean();
        final java.util.concurrent.CountDownLatch lastDeltaSent = new java.util.concurrent.CountDownLatch(1);

        @Override
        public String stream(ChatPrompt prompt, java.util.function.Consumer<String> onDelta, Runnable onEvent) {
            if (trailingEvents.get()) {
                prompts.add(prompt);
                STREAM_CHUNKS.forEach(onDelta);
                lastDeltaSent.countDown();
                for (int i = 0; i < 200; i++) {
                    sleep(50);
                    onEvent.run();   // 끊긴 것을 알아채면 예외 → 여기서 빠져나감
                }
                return String.join("", STREAM_CHUNKS);
            }
            if (endless.get()) {
                prompts.add(prompt);
                onDelta.accept("그늘 ");
                for (int i = 0; i < 500; i++) {
                    sleep(20);
                    onDelta.accept("몬스테라 ");   // 끊긴 뒤 보내면 예외 → 여기서 빠져나감
                }
                throw new IllegalStateException("클라이언트가 끊지 않음 (테스트)");
            }
            if (failingAfterFirstDelta.get()) {
                prompts.add(prompt);
                onDelta.accept(STREAM_CHUNKS.getFirst());
                throw new IllegalStateException("LLM 스트림 중간 실패 (테스트)");
            }
            if (failing.get()) {
                return answer(prompt);
            }
            prompts.add(prompt);
            STREAM_CHUNKS.forEach(onDelta);
            return String.join("", STREAM_CHUNKS);
        }

        private static void sleep(long millis) {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }

        @Override
        public boolean isConfigured() {
            return true;
        }

        @Override
        public String answer(ChatPrompt prompt) {
            prompts.add(prompt);
            if (failing.get()) {
                throw new IllegalStateException("LLM 실패 (테스트)");
            }
            return "그늘 몬스테라를 추천해요.";
        }
    }

    @MockitoBean JwtVerifier jwtVerifier;
    @LocalServerPort int port;
    @Autowired ProductEventListener listener;
    @Autowired KeywordEmbeddingModel embeddingModel;
    @Autowired FakeAnswerGenerator answerGenerator;
    @Autowired JdbcClient jdbcClient;
    @Autowired MeterRegistry meterRegistry;
    @Autowired org.springframework.transaction.support.TransactionTemplate transactionTemplate;
    @Autowired com.justcommit.backend.ai.chatbot.infrastructure.ConversationRepository conversationRepository;

    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();

    @BeforeEach
    void setUp() {
        given(jwtVerifier.parseAccessToken(MEMBER_A)).willReturn(new AuthMember(1L, "MEMBER"));
        given(jwtVerifier.parseAccessToken(MEMBER_B)).willReturn(new AuthMember(2L, "MEMBER"));
        jdbcClient.sql("DELETE FROM chat_conversation").update();
        jdbcClient.sql("DELETE FROM product_vector_store").update();
        jdbcClient.sql("DELETE FROM product_snapshot").update();
        jdbcClient.sql("DELETE FROM species_vector_store").update();
        embeddingModel.failing.set(false);
        answerGenerator.failing.set(false);
        answerGenerator.failingAfterFirstDelta.set(false);
        answerGenerator.endless.set(false);
        answerGenerator.prompts.clear();

        listener.on(v3("ProductRegistered", 1L, OTHER_SPECIES, "ACTIVE", false, 0, "그늘 몬스테라", "그늘에서도 잘 커요"));
        listener.on(v3("ProductRegistered", 2L, OTHER_SPECIES, "ACTIVE", false, 0, "선인장 모음", "건조하게 키워요"));
        listener.on(v3("ProductRegistered", 3L, OTHER_SPECIES, "ACTIVE", false, 0, "그늘 스킨답서스", "그늘 OK"));
        listener.on(v3("ProductStatusChanged", 3L, OTHER_SPECIES, "SOLD_OUT", false, 1, "그늘 스킨답서스", "그늘 OK"));
        listener.on(v3("ProductRegistered", 4L, OTHER_SPECIES, "ACTIVE", false, 0, "그늘 고사리", "그늘"));
        listener.on(v3("ProductStatusChanged", 4L, OTHER_SPECIES, "ACTIVE", true, 1, "그늘 고사리", "그늘"));
    }

    @Test
    @DisplayName("키워드가 달라도 뜻이 맞는 판매 중 상품만 카드로 오고, 판매 완료 · 숨김 · 관계없는 상품은 빠진다")
    void findsSemanticallyMatchingActiveProducts() throws Exception {
        HttpResponse<String> response = send(MEMBER_A, null, "어두운 방에서 키울 식물 있어?");

        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode data = json.readTree(response.body()).get("data");
        assertThat(data.get("conversationId").asString()).isNotBlank();
        assertThat(data.get("answer").asString()).isEqualTo("그늘 몬스테라를 추천해요.");
        assertThat(data.get("answerGenerated").asBoolean()).isTrue();
        assertThat(productIds(data)).containsExactly(1L);
        JsonNode card = data.get("products").get(0);
        assertThat(card.get("title").asString()).isEqualTo("그늘 몬스테라");
        assertThat(card.get("price").asInt()).isEqualTo(15000);
        assertThat(card.get("thumbnailUrl").asString()).isEqualTo("https://img.test/1.jpg");

        ChatPrompt prompt = answerGenerator.prompts.getFirst();
        assertThat(prompt.history()).isEmpty();
        assertThat(prompt.userMessage()).contains("그늘 몬스테라", "질문: 어두운 방에서 키울 식물 있어?")
                .doesNotContain("그늘 스킨답서스", "그늘 고사리");
    }

    @Test
    @DisplayName("[#634] 단계별 Timer: 새 대화는 기록 읽기 없이 임베딩 · 상품 · 품종 검색 · 답변 생성 · 저장 · 전체, 이어 묻기는 기록 읽기도")
    void recordsStageTimers() throws Exception {
        List<String> everyTurn = List.of(ChatbotService.STAGE_EMBEDDING, ChatbotService.STAGE_PRODUCT_SEARCH,
                ChatbotService.STAGE_SPECIES_SEARCH, ChatbotService.STAGE_SEARCH, ChatbotService.STAGE_ANSWER, ChatbotService.STAGE_SAVE,
                ChatbotService.STAGE_TOTAL);
        Map<String, Long> before = counts();

        String conversationId = data(send(MEMBER_A, null, "어두운 방에서 키울 식물 있어?"))
                .get("conversationId").asString();

        for (String stage : everyTurn) {
            assertThat(count(stage)).as(stage).isEqualTo(before.get(stage) + 1);
        }
        assertThat(count(ChatbotService.STAGE_HISTORY)).isEqualTo(before.get(ChatbotService.STAGE_HISTORY));

        assertThat(send(MEMBER_A, conversationId, "물은 얼마나 줘?").statusCode()).isEqualTo(200);

        assertThat(count(ChatbotService.STAGE_HISTORY)).isEqualTo(before.get(ChatbotService.STAGE_HISTORY) + 1);
        assertThat(count(ChatbotService.STAGE_TOTAL)).isEqualTo(before.get(ChatbotService.STAGE_TOTAL) + 2);
    }

    @Test
    @DisplayName("[#634] 임베딩 실패(503)는 임베딩 · 전체가 실패로, LLM 실패는 답변 생성만 실패로 남고 전체는 성공(고정 문장 응답)")
    void recordsStageTimersOnFailure() throws Exception {
        Map<String, Long> before = counts();
        long embeddingFailures = failures(ChatbotService.STAGE_EMBEDDING);
        long totalFailures = failures(ChatbotService.STAGE_TOTAL);
        long answerFailures = failures(ChatbotService.STAGE_ANSWER);
        embeddingModel.failing.set(true);

        assertThat(send(MEMBER_A, null, "어두운 방").statusCode()).isEqualTo(503);

        assertThat(failures(ChatbotService.STAGE_EMBEDDING)).isEqualTo(embeddingFailures + 1);
        assertThat(failures(ChatbotService.STAGE_TOTAL)).isEqualTo(totalFailures + 1);
        assertThat(count(ChatbotService.STAGE_TOTAL)).isEqualTo(before.get(ChatbotService.STAGE_TOTAL));

        embeddingModel.failing.set(false);
        answerGenerator.failing.set(true);
        assertThat(send(MEMBER_A, null, "어두운 방").statusCode()).isEqualTo(200);

        assertThat(failures(ChatbotService.STAGE_ANSWER)).isEqualTo(answerFailures + 1);
        assertThat(count(ChatbotService.STAGE_ANSWER)).isEqualTo(before.get(ChatbotService.STAGE_ANSWER));
        assertThat(count(ChatbotService.STAGE_TOTAL)).isEqualTo(before.get(ChatbotService.STAGE_TOTAL) + 1);
    }

    private Map<String, Long> counts() {
        Map<String, Long> counts = new HashMap<>();
        for (String stage : List.of(ChatbotService.STAGE_HISTORY, ChatbotService.STAGE_EMBEDDING,
                ChatbotService.STAGE_PRODUCT_SEARCH, ChatbotService.STAGE_SPECIES_SEARCH, ChatbotService.STAGE_SEARCH,
                ChatbotService.STAGE_ANSWER,
                ChatbotService.STAGE_SAVE, ChatbotService.STAGE_TOTAL)) {
            counts.put(stage, count(stage));
        }
        return counts;
    }

    private long count(String stage) {
        return meterRegistry.get(ChatbotService.METRIC).tag("stage", stage)
                .tag("outcome", StageTimers.SUCCESS).timer().count();
    }

    // 실패 Timer는 처음 실패할 때 생기므로 없으면 0건
    private long failures(String stage) {
        Timer timer = meterRegistry.find(ChatbotService.METRIC).tag("stage", stage)
                .tag("outcome", StageTimers.FAILURE).timer();
        return timer == null ? 0 : timer.count();
    }

    @Test
    @DisplayName("같은 conversationId로 이어 물으면 이전 질문 · 답변이 프롬프트에 들어가고, 검색은 직전 질문까지 붙여 한다")
    void continuesConversation() throws Exception {
        String conversationId = data(send(MEMBER_A, null, "어두운 방에서 키울 식물 있어?"))
                .get("conversationId").asString();

        HttpResponse<String> second = send(MEMBER_A, conversationId, "물은 얼마나 줘?");

        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(data(second).get("conversationId").asString()).isEqualTo(conversationId);
        // 「물은 얼마나 줘?」만으로는 「어두운」이 없어 그늘 상품을 못 찾지만, 직전 질문을 붙여 찾는다
        assertThat(productIds(data(second))).containsExactly(1L);
        ChatPrompt prompt = answerGenerator.prompts.get(1);
        assertThat(prompt.history()).containsExactly(
                new ChatTurn(ChatTurn.Role.USER, "어두운 방에서 키울 식물 있어?"),
                new ChatTurn(ChatTurn.Role.ASSISTANT, "그늘 몬스테라를 추천해요."));
    }

    @Test
    @DisplayName("맞는 상품이 없는 상황 질문은 가장 가까운 판매 중 상품을 대안으로 넣고, 답변에 나온 대안만 카드로 준다")
    void addsAlternativesWhenNoProductMatches() throws Exception {
        // 「개업 선물」은 스텁 축에 없는 낱말이라 모든 상품과 유사도가 0.28 미만 → 맞는 상품 0개
        HttpResponse<String> response = send(MEMBER_A, null, "개업 선물로 뭐가 좋아?");

        assertThat(response.statusCode()).isEqualTo(200);
        // 가짜 LLM 답변 「그늘 몬스테라를 추천해요.」에 나온 대안만 카드로
        assertThat(productIds(data(response))).containsExactly(1L);
        assertThat(answerGenerator.prompts.getFirst().userMessage())
                .contains("질문과 비슷한 판매 중 상품이 없습니다.",
                        "<alternative title=\"그늘 몬스테라\"", "<alternative title=\"선인장 모음\"")
                .doesNotContain("그늘 스킨답서스", "그늘 고사리");
    }

    @Test
    @DisplayName("맞는 상품이 없는데 LLM이 실패하면 대안 카드 없이 고정 문장만 준다")
    void llmFailureWithoutProductsHasNoAlternativeCards() throws Exception {
        answerGenerator.failing.set(true);

        JsonNode data = data(send(MEMBER_A, null, "개업 선물로 뭐가 좋아?"));

        assertThat(data.get("answer").asString()).isEqualTo("지금은 답변을 만들지 못했어요. 잠시 후 다시 물어봐 주세요.");
        assertThat(productIds(data)).isEmpty();
    }

    @Test
    @DisplayName("다른 회원의 대화는 403, 없는 대화는 404이고 LLM을 부르지 않는다")
    void rejectsOthersConversation() throws Exception {
        String conversationId = data(send(MEMBER_A, null, "어두운 방 식물")).get("conversationId").asString();
        answerGenerator.prompts.clear();

        HttpResponse<String> other = send(MEMBER_B, conversationId, "나도 물어볼래");
        HttpResponse<String> missing = send(MEMBER_A, "00000000-0000-0000-0000-000000000000", "없는 대화");

        assertThat(other.statusCode()).isEqualTo(403);
        assertThat(json.readTree(other.body()).get("code").asString()).isEqualTo("CONVERSATION_FORBIDDEN");
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(json.readTree(missing.body()).get("code").asString()).isEqualTo("CONVERSATION_NOT_FOUND");
        assertThat(answerGenerator.prompts).isEmpty();
    }

    @Test
    @DisplayName("LLM이 실패해도 200으로 고정 문장과 찾은 상품 카드를 준다")
    void llmFailureStillReturnsProducts() throws Exception {
        answerGenerator.failing.set(true);

        HttpResponse<String> response = send(MEMBER_A, null, "어두운 방에서 키울 식물");

        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode data = data(response);
        assertThat(data.get("answerGenerated").asBoolean()).isFalse();
        assertThat(data.get("answer").asString()).contains("답변을 만들지 못했어요");
        assertThat(productIds(data)).containsExactly(1L);
    }

    @Test
    @DisplayName("질문 임베딩이 실패하면 503 CHATBOT_UNAVAILABLE이고 대화를 남기지 않는다")
    void embeddingFailureIs503() throws Exception {
        embeddingModel.failing.set(true);

        HttpResponse<String> response = send(MEMBER_A, null, "어두운 방");

        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(json.readTree(response.body()).get("code").asString()).isEqualTo("CHATBOT_UNAVAILABLE");
        assertThat(jdbcClient.sql("SELECT count(*) FROM chat_conversation").query(Integer.class).single()).isZero();
    }

    @Test
    @DisplayName("품종 문서는 품종 의미 검색의 최소 유사도를 넘는 것만 근거로 넣고, 없으면 「맞는 품종 정보 없음」을 넣는다")
    void speciesGroundingUsesSpeciesSearchThreshold() throws Exception {
        // 산세베리아(93)는 「그늘」 축이라 「어두운」 질문과 가깝고, 몬스테라(62)는 「건조」 축이라 최소 유사도 0.35 미만
        speciesVector(93, "산세베리아 그늘에서도 잘 자람");
        speciesVector(62, "몬스테라 건조하게");

        JsonNode matched = data(send(MEMBER_A, null, "어두운 방에서 키울 식물 있어?"));
        JsonNode unmatched = data(send(MEMBER_A, null, "로즈마리 키우는 법"));

        assertThat(matched.get("species").valueStream().map(s -> s.get("speciesId").asInt()).toList())
                .containsExactly(93);
        assertThat(answerGenerator.prompts.get(0).userMessage())
                .contains("<species name=\"산세베리아\">", "산세베리아 그늘에서도 잘 자람")
                .doesNotContain("몬스테라 건조하게");
        assertThat(unmatched.get("species")).isEmpty();
        assertThat(answerGenerator.prompts.get(1).userMessage()).contains("질문과 맞는 품종 정보가 없습니다.");
    }

    @Test
    @DisplayName("[#612] 질문에 품종 이름이 있으면 최소 유사도 미만이어도 그 품종 문서를 맨 앞 근거로 넣는다")
    void speciesNameInQuestionComesFirst() throws Exception {
        speciesVector(93, "산세베리아 그늘에서도 잘 자람");
        speciesVector(62, "몬스테라 건조하게");

        JsonNode data = data(send(MEMBER_A, null, "어두운 방에서 몬스테라 키워도 돼?"));

        assertThat(data.get("species").valueStream().map(s -> s.get("speciesId").asInt()).toList())
                .containsExactly(62, 93);
        assertThat(answerGenerator.prompts.get(0).userMessage()).contains("<species name=\"몬스테라\">", "몬스테라 건조하게");
    }

    @Test
    @DisplayName("빈 질문 · 300자 넘는 질문은 400, 토큰이 없으면 401")
    void validatesInput() throws Exception {
        assertThat(send(MEMBER_A, null, " ").statusCode()).isEqualTo(400);
        assertThat(send(MEMBER_A, null, "가".repeat(301)).statusCode()).isEqualTo(400);
        assertThat(send(MEMBER_A, null, "가".repeat(300)).statusCode()).isEqualTo(200);
        assertThat(send(null, null, "어두운 방").statusCode()).isEqualTo(401);
    }

    private HttpResponse<String> send(String token, String conversationId, String message) throws Exception {
        String body = json.writeValueAsString(conversationId == null
                ? java.util.Map.of("message", message)
                : java.util.Map.of("conversationId", conversationId, "message", message));
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/chatbot/messages"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    // ===== 스트리밍 (#635) =====

    record SseEvent(String name, JsonNode data) {
    }

    @Test
    @DisplayName("[#635] 스트리밍은 상품 카드 → 답변 조각(마크다운 강조 제거) → 끝(대화 ID · 메시지 ID) 순서이고, 저장된 기록은 기존 API와 같다")
    void streamsProductsThenDeltasThenDone() throws Exception {
        HttpResponse<String> response = stream(MEMBER_A, null, "어두운 방에서 키울 식물 있어?");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("text/event-stream");
        assertThat(response.headers().firstValue("X-Accel-Buffering")).hasValue("no");
        List<SseEvent> events = events(response.body());
        assertThat(events.stream().map(SseEvent::name).toList())
                .containsExactly("products", "delta", "delta", "delta", "delta", "done");
        assertThat(productIds(events.getFirst().data())).containsExactly(1L);

        String shown = events.stream().filter(e -> e.name().equals("delta"))
                .map(e -> e.data().get("text").asString()).reduce("", String::concat);
        assertThat(shown).isEqualTo("그늘 몬스테라를 추천해요.");

        JsonNode done = doneEvent(response.body());
        assertThat(done.get("answer").asString()).isEqualTo("그늘 몬스테라를 추천해요.");
        assertThat(done.get("answerGenerated").asBoolean()).isTrue();
        assertThat(productIds(done)).containsExactly(1L);
        String conversationId = done.get("conversationId").asString();
        long messageId = done.get("messageId").asLong();
        assertThat(jdbcClient.sql("SELECT content FROM chat_message WHERE id = :id AND role = 'ASSISTANT'")
                .param("id", messageId).query(String.class).single()).isEqualTo("그늘 몬스테라를 추천해요.");

        // 같은 질문을 기존 API로 보내 저장된 질문 · 답변이 같은지
        String plainId = data(send(MEMBER_A, null, "어두운 방에서 키울 식물 있어?")).get("conversationId").asString();
        assertThat(messages(conversationId)).isEqualTo(messages(plainId))
                .containsExactly("USER:어두운 방에서 키울 식물 있어?", "ASSISTANT:그늘 몬스테라를 추천해요.");

        // 이어 묻기도 스트리밍으로: 이전 기록이 프롬프트에 들어감
        JsonNode second = doneEvent(stream(MEMBER_A, conversationId, "물은 얼마나 줘?").body());
        assertThat(second.get("conversationId").asString()).isEqualTo(conversationId);
        assertThat(answerGenerator.prompts.getLast().history()).hasSize(2);
    }

    @Test
    @DisplayName("[#635] 답변 생성이 조각을 보낸 뒤 실패해도 끝 이벤트는 고정 문장 + 상품 카드이고, 고정 문장으로 저장한다")
    void streamFallsBackWhenLlmFailsMidway() throws Exception {
        answerGenerator.failingAfterFirstDelta.set(true);

        HttpResponse<String> response = stream(MEMBER_A, null, "어두운 방에서 키울 식물");

        assertThat(response.statusCode()).isEqualTo(200);
        JsonNode done = doneEvent(response.body());
        assertThat(done.get("answerGenerated").asBoolean()).isFalse();
        assertThat(done.get("answer").asString())
                .isEqualTo("지금은 답변을 만들지 못했어요. 질문과 비슷한 판매 중 식물을 찾아 두었으니 아래 상품을 확인해 주세요.");
        assertThat(productIds(done)).containsExactly(1L);
        assertThat(messages(done.get("conversationId").asString()))
                .containsExactly("USER:어두운 방에서 키울 식물", "ASSISTANT:" + done.get("answer").asString());
    }

    @Test
    @DisplayName("[#635] 맞는 상품이 없으면 products 이벤트는 빈 목록이고, 답변에 나온 대안 상품은 끝 이벤트 카드로 온다")
    void streamSendsAlternativeCardsInDone() throws Exception {
        HttpResponse<String> response = stream(MEMBER_A, null, "개업 선물로 뭐가 좋아?");

        assertThat(productIds(events(response.body()).getFirst().data())).isEmpty();
        assertThat(productIds(doneEvent(response.body()))).containsExactly(1L);
    }

    @Test
    @DisplayName("[#635] 스트리밍도 검색 전 오류는 기존 API와 같은 HTTP 응답: 다른 회원 403 · 없는 대화 404 · 임베딩 실패 503 · 빈 질문 400 · 토큰 없음 401")
    void streamErrorsBeforeStreamingAreHttpErrors() throws Exception {
        String conversationId = data(send(MEMBER_A, null, "어두운 방 식물")).get("conversationId").asString();

        HttpResponse<String> other = stream(MEMBER_B, conversationId, "나도 물어볼래");
        HttpResponse<String> missing = stream(MEMBER_A, "00000000-0000-0000-0000-000000000000", "없는 대화");
        embeddingModel.failing.set(true);
        HttpResponse<String> unavailable = stream(MEMBER_A, null, "어두운 방");
        embeddingModel.failing.set(false);

        assertThat(other.statusCode()).isEqualTo(403);
        assertThat(json.readTree(other.body()).get("code").asString()).isEqualTo("CONVERSATION_FORBIDDEN");
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(json.readTree(missing.body()).get("code").asString()).isEqualTo("CONVERSATION_NOT_FOUND");
        assertThat(unavailable.statusCode()).isEqualTo(503);
        assertThat(json.readTree(unavailable.body()).get("code").asString()).isEqualTo("CHATBOT_UNAVAILABLE");
        assertThat(stream(MEMBER_A, null, " ").statusCode()).isEqualTo(400);
        assertThat(stream(null, null, "어두운 방").statusCode()).isEqualTo(401);
        assertThat(jdbcClient.sql("SELECT count(*) FROM chat_conversation").query(Integer.class).single()).isOne();
    }

    @Test
    @DisplayName("[#635] 클라이언트가 답변 도중 끊으면 LLM 호출을 멈추고 대화를 저장하지 않는다")
    void streamStopsAndSavesNothingWhenClientDisconnects() throws Exception {
        answerGenerator.endless.set(true);
        long totalFailures = streamFailures(ChatbotService.STAGE_TOTAL);

        HttpResponse<java.io.InputStream> response = http.send(streamRequest(MEMBER_A, null, "어두운 방에서 키울 식물"),
                HttpResponse.BodyHandlers.ofInputStream());
        try (var reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(response.body(), java.nio.charset.StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null && !line.equals("event:delta")) {
                // 첫 답변 조각까지 읽고 끊는다
            }
        }

        // 스트림 스레드가 끊긴 것을 알아채고 실패로 남길 때까지
        long deadline = System.currentTimeMillis() + 10_000;
        while (streamFailures(ChatbotService.STAGE_TOTAL) == totalFailures && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertThat(streamFailures(ChatbotService.STAGE_TOTAL)).isEqualTo(totalFailures + 1);
        assertThat(jdbcClient.sql("SELECT count(*) FROM chat_conversation").query(Integer.class).single()).isZero();
    }

    @Test
    @DisplayName("[#635] 클라이언트가 마지막 조각을 받은 뒤 끝 이벤트 전에 끊으면, 조각이 없는 동안 연결을 확인해 대화를 저장하지 않는다")
    void streamSavesNothingWhenClientDisconnectsAfterLastDelta() throws Exception {
        answerGenerator.trailingEvents.set(true);
        try {
            long totalFailures = streamFailures(ChatbotService.STAGE_TOTAL);

            HttpResponse<java.io.InputStream> response = http.send(streamRequest(MEMBER_A, null, "어두운 방에서 키울 식물"),
                    HttpResponse.BodyHandlers.ofInputStream());
            try (var reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(response.body(), java.nio.charset.StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null && !line.equals("event:delta")) {
                    // 첫 답변 조각까지 읽고, 서버가 마지막 조각까지 보낸 뒤 끊는다
                }
                assertThat(answerGenerator.lastDeltaSent.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            }

            long deadline = System.currentTimeMillis() + 10_000;
            while (streamFailures(ChatbotService.STAGE_TOTAL) == totalFailures && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
            }
            assertThat(streamFailures(ChatbotService.STAGE_TOTAL)).isEqualTo(totalFailures + 1);
            assertThat(jdbcClient.sql("SELECT count(*) FROM chat_conversation").query(Integer.class).single()).isZero();
        } finally {
            answerGenerator.trailingEvents.set(false);
        }
    }

    @Test
    @DisplayName("[#635] 같은 대화의 저장이 동시에 오면 대화 행 잠금으로 차례로 저장돼 질문 · 답변 순서가 섞이지 않는다")
    void sameConversationSavesAreSerialized() throws Exception {
        java.util.UUID conversationId = java.util.UUID.randomUUID();
        jdbcClient.sql("INSERT INTO chat_conversation (id, member_id) VALUES (:id, 1)").param("id", conversationId).update();
        java.util.concurrent.CountDownLatch firstSaved = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseFirst = new java.util.concurrent.CountDownLatch(1);

        var first = java.util.concurrent.CompletableFuture.runAsync(() -> transactionTemplate.executeWithoutResult(status -> {
            conversationRepository.appendExchange(conversationId, "질문 A", "답변 A");
            firstSaved.countDown();
            await(releaseFirst);
        }));
        assertThat(firstSaved.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        var second = java.util.concurrent.CompletableFuture.runAsync(() -> transactionTemplate.executeWithoutResult(
                status -> conversationRepository.appendExchange(conversationId, "질문 B", "답변 B")));

        // 첫 저장이 커밋하기 전에는 두 번째 저장이 대화 행 잠금에서 기다린다
        Thread.sleep(300);
        assertThat(second).isNotDone();
        releaseFirst.countDown();
        first.get(5, java.util.concurrent.TimeUnit.SECONDS);
        second.get(5, java.util.concurrent.TimeUnit.SECONDS);

        assertThat(messages(conversationId.toString()))
                .containsExactly("USER:질문 A", "ASSISTANT:답변 A", "USER:질문 B", "ASSISTANT:답변 B");
    }

    private static void await(java.util.concurrent.CountDownLatch latch) {
        try {
            assertThat(latch.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("[#635] 스트리밍은 단계별 시간을 ai.chatbot.stream.stage에 따로 남기고, 첫 조각까지 시간(first_delta)도 남긴다")
    void streamRecordsStageTimers() throws Exception {
        long firstDelta = streamCount(ChatbotService.STAGE_FIRST_DELTA);
        long total = streamCount(ChatbotService.STAGE_TOTAL);
        long answer = streamCount(ChatbotService.STAGE_ANSWER);
        long embedding = streamCount(ChatbotService.STAGE_EMBEDDING);
        long plainTotal = count(ChatbotService.STAGE_TOTAL);
        long fallbackFirstDelta = streamFailures(ChatbotService.STAGE_FIRST_DELTA);

        doneEvent(stream(MEMBER_A, null, "어두운 방에서 키울 식물 있어?").body());

        assertThat(streamCount(ChatbotService.STAGE_FIRST_DELTA)).isEqualTo(firstDelta + 1);
        assertThat(streamCount(ChatbotService.STAGE_TOTAL)).isEqualTo(total + 1);
        assertThat(streamCount(ChatbotService.STAGE_ANSWER)).isEqualTo(answer + 1);
        assertThat(streamCount(ChatbotService.STAGE_EMBEDDING)).isEqualTo(embedding + 1);
        assertThat(count(ChatbotService.STAGE_TOTAL)).isEqualTo(plainTotal);

        // 첫 조각 전에 답변 생성이 실패하면 고정 문장이 첫 글자 → first_delta는 failure
        answerGenerator.failing.set(true);
        doneEvent(stream(MEMBER_A, null, "어두운 방").body());
        assertThat(streamFailures(ChatbotService.STAGE_FIRST_DELTA)).isEqualTo(fallbackFirstDelta + 1);
    }

    private HttpResponse<String> stream(String token, String conversationId, String message) throws Exception {
        return http.send(streamRequest(token, conversationId, message), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest streamRequest(String token, String conversationId, String message) {
        String body = json.writeValueAsString(conversationId == null
                ? java.util.Map.of("message", message)
                : java.util.Map.of("conversationId", conversationId, "message", message));
        HttpRequest.Builder request = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/api/v1/chatbot/messages/stream"))
                .header("Content-Type", "application/json")
                // SSE 클라이언트처럼 text/event-stream만: 오류도 ApiResponse JSON으로 와야 함 (ChatbotStreamAcceptFilter)
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return request.build();
    }

    // 「event:이름」 「data:JSON」 줄을 빈 줄로 나눈 이벤트 목록 (끝 이벤트 포함)
    private List<SseEvent> events(String body) {
        List<SseEvent> events = new java.util.ArrayList<>();
        for (String block : body.split("\n\n")) {
            String name = null;
            StringBuilder data = new StringBuilder();
            for (String line : block.split("\n")) {
                if (line.startsWith("event:")) {
                    name = line.substring("event:".length()).strip();
                } else if (line.startsWith("data:")) {
                    data.append(line.substring("data:".length()));
                }
            }
            if (name != null) {
                events.add(new SseEvent(name, json.readTree(data.toString())));
            }
        }
        return events;
    }

    private JsonNode doneEvent(String body) {
        List<SseEvent> events = events(body);
        assertThat(events.getLast().name()).isEqualTo("done");
        return events.getLast().data();
    }

    private List<String> messages(String conversationId) {
        return jdbcClient.sql("SELECT role, content FROM chat_message WHERE conversation_id = CAST(:id AS uuid) ORDER BY id")
                .param("id", conversationId)
                .query((rs, rowNum) -> rs.getString("role") + ":" + rs.getString("content"))
                .list();
    }

    private long streamCount(String stage) {
        return meterRegistry.get(ChatbotService.STREAM_METRIC).tag("stage", stage)
                .tag("outcome", StageTimers.SUCCESS).timer().count();
    }

    private long streamFailures(String stage) {
        Timer timer = meterRegistry.find(ChatbotService.STREAM_METRIC).tag("stage", stage)
                .tag("outcome", StageTimers.FAILURE).timer();
        return timer == null ? 0 : timer.count();
    }

    private void speciesVector(int speciesId, String content) {
        jdbcClient.sql("INSERT INTO species_vector_store (id, content, metadata, embedding) "
                        + "VALUES (:id, :content, '{}'::json, CAST(:v AS vector))")
                .param("id", speciesId)
                .param("content", content)
                .param("v", java.util.Arrays.toString(embeddingModel.vectorOf(content)).replace(" ", ""))
                .update();
    }

    private JsonNode data(HttpResponse<String> response) {
        return json.readTree(response.body()).get("data");
    }

    private static List<Long> productIds(JsonNode data) {
        return data.get("products").valueStream().map(p -> p.get("productId").asLong()).toList();
    }
}
