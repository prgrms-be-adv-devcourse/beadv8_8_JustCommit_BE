package com.justcommit.backend.ai.chatbot.application;

import com.justcommit.backend.ai.chatbot.application.ChatSearchResult.ProductHit;
import com.justcommit.backend.ai.chatbot.application.ChatSearchResult.SpeciesHit;
import com.justcommit.backend.ai.chatbot.infrastructure.ChatSearchRepository;
import com.justcommit.backend.ai.chatbot.infrastructure.ConversationRepository;
import com.justcommit.backend.ai.common.StageTimers;
import com.justcommit.backend.ai.search.application.QueryEmbedder;
import com.justcommit.backend.ai.search.application.SpeciesNameMatcher;
import com.justcommit.backend.ai.search.infrastructure.SpeciesSearchQueryRepository;
import com.justcommit.backend.ai.search.infrastructure.SpeciesSearchQueryRepository.SimilarSpecies;
import com.justcommit.backend.common.exception.BusinessException;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.core.task.support.ContextPropagatingTaskDecorator;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 챗봇 메시지 (#300 · #302): 대화 주인 확인 → 질문 임베딩(이어 묻기는 직전 질문 + 이번 질문) → 상품 · 품종 의미 검색
 * (맞는 상품이 없으면 가장 가까운 판매 중 상품을 대안으로) → LLM 답변 → 대화 기록 저장.
 * 질문 임베딩과 품종 찾기는 품종 의미 검색(#570)의 QueryEmbedder(3초 · 재시도 없음) · SpeciesSearchQueryRepository · 최소 유사도를 같이 쓴다.
 * 외부 호출(임베딩 · LLM)은 트랜잭션 밖에서 하고, 저장만 짧은 트랜잭션으로 묶는다.
 * - 임베딩 실패: 검색을 못 하므로 503 CHATBOT_UNAVAILABLE (대화 기록도 남기지 않음)
 * - LLM 실패 · 키 없음: 고정 문장 + 찾은 상품 카드 (answerGenerated=false)
 *
 * 단계별 시간(#634)은 {@code ai.chatbot.stage}: 대화 기록 읽기(이어 묻기만) · 질문 임베딩 · 상품 검색(대안 포함) · 품종 검색 ·
 * 두 검색을 동시에 한 전체(#636) · 답변 생성(키가 있을 때만) · 저장 · 전체를 {@code outcome}(success · failure)으로 나눠 남긴다. 답변 생성 실패는 고정 문장으로
 * 응답하므로 전체는 성공, 404 · 403 · 503은 전체도 실패. 구간 범위 5ms ~ 30초 (Gateway 응답 제한 20초를 덮음).
 *
 * 상품 검색과 품종 검색은 서로 결과를 쓰지 않으므로 가상 스레드 두 개에서 동시에 한다 (#636). 상품 검색이 실패하면 품종 검색을
 * 기다리지 않고 바로 그 예외를 던지고(차례로 하던 때와 같은 응답), 품종 검색은 시작부터 species-search-timeout(기본 2초)까지만 기다린다.
 * 넘으면 품종 검색이 실패했을 때와 같이 응답한다 (DB 쿼리는 뒤에서 끝까지 돈다). 단계 시간은 검색마다 따로 남는다.
 * 질문 임베딩 캐시는 회원마다 따로 쓴다 ({@link QueryEmbedder#chatbotScope}).
 *
 * <p>스트리밍(#635)은 같은 단계를 {@code ai.chatbot.stream.stage}에 따로 남기고(전체 응답과 섞지 않게), 요청 시작부터
 * 첫 글자가 화면에 갈 때까지를 {@code first_delta}로 남긴다: LLM 조각이면 success, 답변 생성 실패로 고정 문장이 첫 글자면 failure.
 * 검색까지({@link #prepareStream})는 요청 스레드에서 해서 404 · 403 · 503은 기존 API와 같은 HTTP 응답이 되고,
 * 답변 생성 · 저장({@link #stream})만 스트림으로 보낸다. 클라이언트가 중간에 끊으면 LLM 호출을 멈추고 대화를 저장하지 않는다.
 * 조각이 없는 구간(첫 조각 전 · 마지막 조각 뒤)도 LLM 이벤트마다 응답 상태를 보고 1초마다 SSE 주석으로 연결을 확인하며,
 * 저장 직전에 한 번 더 확인한다. 끝 이벤트 쓰기는 저장 뒤라, 저장 직후 끊긴 경우만 대화가 남는다.
 */
@Slf4j
@Service
public class ChatbotService {

    static final String FALLBACK_WITH_PRODUCTS = "지금은 답변을 만들지 못했어요. 질문과 비슷한 판매 중 식물을 찾아 두었으니 아래 상품을 확인해 주세요.";
    static final String FALLBACK_WITHOUT_PRODUCTS = "지금은 답변을 만들지 못했어요. 잠시 후 다시 물어봐 주세요.";

    public static final String METRIC = "ai.chatbot.stage";
    public static final String STAGE_HISTORY = "history";
    public static final String STAGE_EMBEDDING = "embedding";
    public static final String STAGE_PRODUCT_SEARCH = "product_search";
    public static final String STAGE_SPECIES_SEARCH = "species_search";
    // 상품 · 품종 검색을 동시에 한 전체 (두 검색 중 긴 쪽 + 스레드 전환, #636). 다른 단계와 겹치므로 단계 합에 넣지 않는다
    public static final String STAGE_SEARCH = "search";
    public static final String STAGE_ANSWER = "answer";
    public static final String STAGE_SAVE = "save";
    public static final String STAGE_TOTAL = "total";
    public static final String STREAM_METRIC = "ai.chatbot.stream.stage";
    public static final String STAGE_FIRST_DELTA = "first_delta";
    // 조각이 없는 동안 연결을 확인하는 간격 (SSE 주석 한 줄). 끊긴 뒤 첫 쓰기는 성공할 수 있어 두 번째 쓰기에서 알아챔
    static final Duration STREAM_PING_INTERVAL = Duration.ofSeconds(1);

    private final ConversationRepository conversationRepository;
    private final ChatSearchRepository searchRepository;
    private final SpeciesSearchQueryRepository speciesQueryRepository;
    private final SpeciesNameMatcher speciesNameMatcher;
    private final QueryEmbedder queryEmbedder;
    private final AnswerGenerator answerGenerator;
    private final ChatPromptFactory promptFactory;
    private final TransactionTemplate transactionTemplate;
    private final int productTopK;
    private final int alternativeTopK;
    private final int speciesTopK;
    private final double productMinSimilarity;
    private final double speciesMinSimilarity;
    private final int historySize;
    private final StageTimers timers;
    private final StageTimers streamTimers;
    // 상품 · 품종 검색 동시 실행용 (요청마다 가상 스레드 2개, DB 연결 풀이 실제 동시 수를 막음). 로그 traceId를 넘겨준다
    private final SimpleAsyncTaskExecutor searchExecutor;
    // 품종 검색을 기다리는 최대 시간 (검색 시작부터)
    private final Duration speciesSearchTimeout;

    public ChatbotService(
            ConversationRepository conversationRepository,
            ChatSearchRepository searchRepository,
            SpeciesSearchQueryRepository speciesQueryRepository,
            SpeciesNameMatcher speciesNameMatcher,
            QueryEmbedder queryEmbedder,
            AnswerGenerator answerGenerator,
            ChatPromptFactory promptFactory,
            TransactionTemplate transactionTemplate,
            @Value("${custom.chatbot.product-top-k:6}") int productTopK,
            @Value("${custom.chatbot.alternative-top-k:3}") int alternativeTopK,
            @Value("${custom.chatbot.species-top-k:3}") int speciesTopK,
            @Value("${custom.chatbot.product-min-similarity:0.28}") double productMinSimilarity,
            @Value("${custom.species-search.min-similarity:0.35}") double speciesMinSimilarity,
            @Value("${custom.chatbot.history-size:10}") int historySize,
            @Value("${custom.chatbot.species-search-timeout:2s}") Duration speciesSearchTimeout,
            MeterRegistry meterRegistry) {
        this.conversationRepository = conversationRepository;
        this.searchRepository = searchRepository;
        this.speciesQueryRepository = speciesQueryRepository;
        this.speciesNameMatcher = speciesNameMatcher;
        this.queryEmbedder = queryEmbedder;
        this.answerGenerator = answerGenerator;
        this.promptFactory = promptFactory;
        this.transactionTemplate = transactionTemplate;
        this.productTopK = productTopK;
        this.alternativeTopK = alternativeTopK;
        this.speciesTopK = speciesTopK;
        this.productMinSimilarity = productMinSimilarity;
        this.speciesMinSimilarity = speciesMinSimilarity;
        this.historySize = historySize;
        this.speciesSearchTimeout = speciesSearchTimeout;
        this.timers = new StageTimers(meterRegistry, METRIC, "챗봇 메시지 단계별 시간 (#634)",
                List.of(STAGE_HISTORY, STAGE_EMBEDDING, STAGE_PRODUCT_SEARCH, STAGE_SPECIES_SEARCH, STAGE_SEARCH,
                        STAGE_ANSWER, STAGE_SAVE, STAGE_TOTAL),
                Duration.ofMillis(5), Duration.ofSeconds(30));
        this.streamTimers = new StageTimers(meterRegistry, STREAM_METRIC, "챗봇 스트리밍 메시지 단계별 시간 (#635)",
                List.of(STAGE_HISTORY, STAGE_EMBEDDING, STAGE_PRODUCT_SEARCH, STAGE_SPECIES_SEARCH, STAGE_SEARCH,
                        STAGE_FIRST_DELTA, STAGE_ANSWER, STAGE_SAVE, STAGE_TOTAL),
                Duration.ofMillis(5), Duration.ofSeconds(30));
        this.searchExecutor = new SimpleAsyncTaskExecutor("chatbot-search-");
        this.searchExecutor.setVirtualThreads(true);
        this.searchExecutor.setTaskDecorator(new ContextPropagatingTaskDecorator());
    }

    private record ProductSearch(List<ProductHit> products, List<ProductHit> alternatives) {
    }

    // cards: 화면 상품 카드. 맞는 상품이 있으면 그 상품, 없으면 답변에 제목이 나온 대안 상품만
    public record ChatReply(UUID conversationId, String answer, boolean answerGenerated, ChatSearchResult result,
            List<ProductHit> cards) {
    }

    /**
     * 검색까지 끝낸 한 턴. 스트리밍은 이것을 받아 상품 카드를 먼저 보내고 {@link #stream}으로 답변을 이어 보낸다.
     * startedAt은 요청 시작 시각({@link System#nanoTime()}), 첫 글자 · 전체 시간의 기준
     */
    public record PreparedTurn(long memberId, UUID conversationId, boolean isNew, String question,
            List<ChatTurn> history, ChatSearchResult result, long startedAt) {
    }

    private record SavedTurn(ChatReply reply, long messageId) {
    }

    public ChatReply send(long memberId, UUID conversationId, String message) {
        long startedAt = System.nanoTime();
        return timers.time(STAGE_TOTAL, () -> {
            PreparedTurn turn = prepare(timers, memberId, conversationId, message, startedAt);
            String answer = null;
            int llmCalls = 0;
            if (answerGenerator.isConfigured()) {
                llmCalls = 1;
                try {
                    answer = timers.time(STAGE_ANSWER, () -> plainText(answerGenerator.answer(prompt(turn))));
                } catch (RuntimeException e) {
                    // 실패(시간 초과 등)도 outcome=failure로 남는다: 고정 문장으로 답하기 전에 사용자가 기다린 시간
                    log.warn("챗봇 답변 생성 실패, 고정 문장으로 답함: conversationId={}, error={}",
                            turn.conversationId(), e.toString());
                }
            }
            return save(timers, turn, answer, llmCalls, false).reply();
        });
    }

    /** 스트리밍 1단계 (요청 스레드): 대화 주인 확인 · 임베딩 · 검색. 404 · 403 · 503은 여기서 예외로 끝난다 */
    public PreparedTurn prepareStream(long memberId, UUID conversationId, String message) {
        long startedAt = System.nanoTime();
        try {
            return prepare(streamTimers, memberId, conversationId, message, startedAt);
        } catch (RuntimeException e) {
            streamTimers.recordFailure(STAGE_TOTAL, startedAt);
            throw e;
        }
    }

    /** 동시 스트림 상한으로 스트림을 열지 못함 (503): 검색은 끝났으니 전체 실패로만 남긴다 */
    public void rejectStream(PreparedTurn turn) {
        log.warn("챗봇 스트림 거절(동시 스트림 상한): conversationId={}", turn.conversationId());
        streamTimers.recordFailure(STAGE_TOTAL, turn.startedAt());
    }

    /**
     * 스트리밍 2단계 (스트림 스레드): 답변 조각을 보내고, 끝나면 전체 답변으로 저장한 뒤 끝 이벤트를 보낸다.
     * 답변 생성이 실패하면(조각을 보낸 뒤라도) 고정 문장 + 상품 카드로 끝낸다 — 화면은 끝 이벤트의 answer로 바꿔 쓴다.
     * 예외를 밖으로 던지지 않는다 (스트림 스레드라 받을 곳이 없음)
     */
    public void stream(PreparedTurn turn, ChatStreamSink sink) {
        try {
            String answer = null;
            int llmCalls = 0;
            boolean[] firstSent = {false};
            if (answerGenerator.isConfigured()) {
                llmCalls = 1;
                answer = streamAnswer(turn, sink, () -> {
                    if (!firstSent[0]) {
                        firstSent[0] = true;
                        streamTimers.record(STAGE_FIRST_DELTA, turn.startedAt());
                    }
                });
            }
            // 저장 직전 연결 확인: 이미 끊겼으면 저장하지 않는다
            ensureOpen(sink);
            SavedTurn saved = save(streamTimers, turn, answer, llmCalls, true);
            try {
                sink.done(saved.reply(), saved.messageId());
            } catch (ChatStreamSink.ClientDisconnectedException e) {
                // 대화는 남아 다시 열면 보이지만, 이 응답으로는 최종 답변 · 카드를 못 받았으니 실패로 센다
                log.info("챗봇 스트림 끝 이벤트 전달 실패(저장은 됨): conversationId={}", turn.conversationId());
                streamTimers.recordFailure(STAGE_TOTAL, turn.startedAt());
                return;
            }
            if (!firstSent[0]) {
                // 키 없음 · 첫 조각 전 실패: 끝 이벤트의 고정 문장이 첫 글자 (저장 · 끝 이벤트 쓰기가 끝난 시각까지)
                streamTimers.recordFailure(STAGE_FIRST_DELTA, turn.startedAt());
            }
            streamTimers.record(STAGE_TOTAL, turn.startedAt());
        } catch (ChatStreamSink.ClientDisconnectedException e) {
            log.info("챗봇 스트림 중단(클라이언트 연결 끊김), 대화를 저장하지 않음: conversationId={}, elapsedMs={}",
                    turn.conversationId(), (System.nanoTime() - turn.startedAt()) / 1_000_000);
            streamTimers.recordFailure(STAGE_TOTAL, turn.startedAt());
        } catch (RuntimeException e) {
            log.error("챗봇 스트림 실패: conversationId={}", turn.conversationId(), e);
            streamTimers.recordFailure(STAGE_TOTAL, turn.startedAt());
            try {
                sink.error(ChatbotErrorCode.CHATBOT_UNAVAILABLE);
            } catch (ChatStreamSink.ClientDisconnectedException ignored) {
                // 이미 끊긴 연결
            }
        }
    }

    // 응답이 이미 끝났으면(시간 초과 · 오류) 쓰지 않고, 아니면 SSE 주석으로 확인. 끊겼으면 ClientDisconnectedException
    private static void ensureOpen(ChatStreamSink sink) {
        if (!sink.isOpen()) {
            throw new ChatStreamSink.ClientDisconnectedException(null);
        }
        sink.ping();
    }

    /**
     * 답변 조각을 마크다운 강조를 지워 보내고 전체 답변을 돌려준다. 생성 실패면 null (연결 끊김은 그대로 던짐).
     * 조각이 없는 LLM 이벤트에서도 응답 상태를 보고, 마지막 쓰기에서 STREAM_PING_INTERVAL이 지났으면 연결을 확인한다
     */
    private String streamAnswer(PreparedTurn turn, ChatStreamSink sink, Runnable onFirstText) {
        PlainTextDeltas deltas = new PlainTextDeltas();
        long startedAt = System.nanoTime();
        long[] lastWrite = {startedAt};
        Consumer<String> send = text -> {
            if (!text.isEmpty()) {
                sink.delta(text);
                lastWrite[0] = System.nanoTime();
                onFirstText.run();
            }
        };
        Runnable onEvent = () -> {
            if (!sink.isOpen()) {
                throw new ChatStreamSink.ClientDisconnectedException(null);
            }
            if (System.nanoTime() - lastWrite[0] >= STREAM_PING_INTERVAL.toNanos()) {
                sink.ping();
                lastWrite[0] = System.nanoTime();
            }
        };
        try {
            String raw = answerGenerator.stream(prompt(turn), chunk -> send.accept(deltas.next(chunk)), onEvent);
            send.accept(deltas.flush());
            streamTimers.record(STAGE_ANSWER, startedAt);
            return plainText(raw);
        } catch (ChatStreamSink.ClientDisconnectedException e) {
            streamTimers.recordFailure(STAGE_ANSWER, startedAt);
            throw e;
        } catch (RuntimeException e) {
            streamTimers.recordFailure(STAGE_ANSWER, startedAt);
            if (!sink.isOpen()) {
                // 응답 시간 초과 · 연결 끊김으로 LLM 스트림이 깨진 경우: 고정 문장으로 저장하지 않고 끊김으로
                throw new ChatStreamSink.ClientDisconnectedException(e);
            }
            log.warn("챗봇 답변 생성 실패(스트리밍), 고정 문장으로 답함: conversationId={}, error={}",
                    turn.conversationId(), e.toString());
            return null;
        }
    }

    private PreparedTurn prepare(StageTimers t, long memberId, UUID conversationId, String message, long startedAt) {
        String question = message.strip();

        boolean isNew = conversationId == null;
        UUID id = isNew ? UUID.randomUUID() : conversationId;
        List<ChatTurn> history = List.of();
        if (!isNew) {
            history = t.time(STAGE_HISTORY, () -> loadHistory(memberId, id));
        }

        String searchText = searchText(history, question);
        float[] queryVector = t.time(STAGE_EMBEDDING, () -> embed(memberId, searchText));

        long searchStartedAt = System.nanoTime();
        // 대안 상품 검색(맞는 상품이 0개일 때만 한 번 더 부르는 DB 쿼리)도 상품 검색 단계에 넣는다
        CompletableFuture<ProductSearch> productTask = async(() -> t.time(STAGE_PRODUCT_SEARCH, () -> {
            List<ProductHit> hits = searchRepository.findProducts(queryVector, productTopK, productMinSimilarity);
            return new ProductSearch(hits, alternatives(queryVector, hits));
        }));
        CompletableFuture<List<SpeciesHit>> speciesTask =
                async(() -> t.time(STAGE_SPECIES_SEARCH, () -> findSpecies(queryVector, searchText)))
                        .orTimeout(speciesSearchTimeout.toMillis(), TimeUnit.MILLISECONDS);
        // 상품 → 품종 순서로 결과 · 실패를 꺼낸다. 상품 검색이 실패하면 품종 검색을 기다리지 않고 바로 던진다
        ProductSearch found;
        List<SpeciesHit> species;
        try {
            found = result(productTask);
            species = result(speciesTask);
        } catch (RuntimeException | Error e) {
            t.recordFailure(STAGE_SEARCH, searchStartedAt);
            throw e;
        }
        t.record(STAGE_SEARCH, searchStartedAt);
        ChatSearchResult result = new ChatSearchResult(found.products(), species, found.alternatives());
        return new PreparedTurn(memberId, id, isNew, question, history, result, startedAt);
    }

    private ChatPrompt prompt(PreparedTurn turn) {
        return promptFactory.create(turn.question(), turn.history(), turn.result());
    }

    // answer가 null이면(LLM 실패 · 키 없음) 고정 문장으로 저장한다
    private SavedTurn save(StageTimers t, PreparedTurn turn, String generatedAnswer, int llmCalls, boolean streaming) {
        boolean generated = generatedAnswer != null;
        ChatSearchResult result = turn.result();
        String answer = generated ? generatedAnswer
                : result.products().isEmpty() ? FALLBACK_WITHOUT_PRODUCTS : FALLBACK_WITH_PRODUCTS;

        Long messageId = t.time(STAGE_SAVE, () -> transactionTemplate.execute(status -> {
            if (turn.isNew()) {
                conversationRepository.create(turn.conversationId(), turn.memberId());
            }
            return conversationRepository.appendExchange(turn.conversationId(), turn.question(), answer);
        }));

        log.info("챗봇 메시지: conversationId={}, memberId={}, streaming={}, elapsedMs={}, embeddingCalls=1, "
                        + "llmCalls={}, answerGenerated={}, products={}, alternatives={}, species={}",
                turn.conversationId(), turn.memberId(), streaming, (System.nanoTime() - turn.startedAt()) / 1_000_000,
                llmCalls, generated, result.products().size(), result.alternatives().size(), result.species().size());
        ChatReply reply = new ChatReply(turn.conversationId(), answer, generated, result,
                cards(result, generated ? answer : null));
        return new SavedTurn(reply, messageId == null ? 0L : messageId);
    }

    private <T> CompletableFuture<T> async(Supplier<T> step) {
        return CompletableFuture.supplyAsync(step, searchExecutor);
    }

    // 검색 결과 (끝날 때까지 기다림). 실패면 검색 안에서 난 예외를 감싸지 않고 그대로 던진다
    private <T> T result(CompletableFuture<T> task) {
        try {
            return task.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof TimeoutException timeout) {
                throw new IllegalStateException("챗봇 품종 검색이 " + speciesSearchTimeout.toMillis() + "ms 안에 끝나지 않음",
                        timeout);
            }
            if (e.getCause() instanceof RuntimeException cause) {
                throw cause;
            }
            if (e.getCause() instanceof Error error) {
                throw error;
            }
            throw e;
        }
    }

    /**
     * 검색에 쓸 문장. 이어 묻는 질문(「그중에 물 덜 줘도 되는 건?」)은 그 문장만으로는 무엇을 가리키는지 없어서
     * 직전 질문을 앞에 붙인다. LLM으로 질문을 다시 쓰지 않으므로 임베딩 1번 그대로다 (#297 「질의 압축」 제외와 별개)
     */
    static String searchText(List<ChatTurn> history, String question) {
        for (int i = history.size() - 1; i >= 0; i--) {
            ChatTurn turn = history.get(i);
            if (turn.role() == ChatTurn.Role.USER) {
                return turn.content() + " " + question;
            }
        }
        return question;
    }

    /**
     * 질문과 맞는 판매 중 상품(유사도 하한 이상)이 0개일 때만, 하한 없이 가장 가까운 판매 중 상품을 대안으로 찾는다.
     * 「개업 선물」처럼 상황을 묻는 질문은 상품 문서와 유사도가 낮아 0개가 되기 쉬운데, 그때도 LLM이 대신 권할 상품이 있게 한다.
     * 외부 호출 없이 DB 쿼리만 한 번 더 한다
     */
    private List<ProductHit> alternatives(float[] queryVector, List<ProductHit> products) {
        if (!products.isEmpty()) {
            return List.of();
        }
        return searchRepository.findProducts(queryVector, alternativeTopK, -1.0);
    }

    /**
     * 화면 카드. 대안 상품은 날씨처럼 관계없는 질문에도 찾아지므로 모두 붙이지 않고, LLM 답변에 제목이 나온 것만 붙인다.
     * 답변을 만들지 못했으면(answer null) 대안 카드는 없다
     */
    static List<ProductHit> cards(ChatSearchResult result, String answer) {
        if (!result.products().isEmpty()) {
            return result.products();
        }
        if (answer == null) {
            return List.of();
        }
        return result.alternatives().stream()
                .filter(p -> p.title() != null && !p.title().isBlank() && answer.contains(p.title()))
                .toList();
    }

    /**
     * 화면은 답변을 글자 그대로 보여 주므로 마크다운 강조(**굵게**, __굵게__)를 지운다.
     * 프롬프트에 「마크다운 금지」가 있어도 가끔 섞여 나온다 (#303 품질 점검)
     */
    static String plainText(String answer) {
        return answer.replace("**", "").replace("__", "").strip();
    }

    // 대화 주인 확인: 없는 대화 404, 다른 회원 403
    private List<ChatTurn> loadHistory(long memberId, UUID conversationId) {
        long owner = conversationRepository.findOwner(conversationId)
                .orElseThrow(() -> new BusinessException(ChatbotErrorCode.CONVERSATION_NOT_FOUND));
        if (owner != memberId) {
            throw new BusinessException(ChatbotErrorCode.CONVERSATION_FORBIDDEN);
        }
        return conversationRepository.findRecentTurns(conversationId, historySize);
    }

    /**
     * 품종 의미 검색과 같은 쿼리 · 최소 유사도 · 이름 일치 우선으로 품종을 고르고 문서 본문을 붙인다 (유사도 순 유지).
     * 하나도 없으면 빈 목록 → 프롬프트에 「맞는 품종 정보 없음」이 들어가 LLM이 「목록에 없다」고 답한다
     */
    private List<SpeciesHit> findSpecies(float[] queryVector, String searchText) {
        // 이름 일치 우선 (#612): 품종 의미 검색과 같은 규칙. 검색 문장(이어 묻기는 직전 질문 포함)에 이름이 있는 품종을 먼저
        Map<Integer, Integer> nameMatched = speciesNameMatcher.match(searchText);
        List<SimilarSpecies> similar = speciesQueryRepository.findSimilarSpecies(
                queryVector, speciesMinSimilarity, speciesTopK, nameMatched);
        Map<Integer, String> documents = searchRepository.findSpeciesDocuments(
                similar.stream().map(SimilarSpecies::speciesId).toList());
        return similar.stream()
                .map(s -> new SpeciesHit(s.speciesId(), s.name(), documents.getOrDefault(s.speciesId(), ""),
                        s.similarity()))
                .toList();
    }

    private float[] embed(long memberId, String question) {
        try {
            return queryEmbedder.embed(question, QueryEmbedder.chatbotScope(memberId));
        } catch (RuntimeException e) {
            log.warn("챗봇 질문 임베딩 실패: error={}", e.toString());
            throw new BusinessException(ChatbotErrorCode.CHATBOT_UNAVAILABLE);
        }
    }
}
