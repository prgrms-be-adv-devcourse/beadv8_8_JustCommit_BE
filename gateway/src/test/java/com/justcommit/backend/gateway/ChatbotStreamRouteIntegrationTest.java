package com.justcommit.backend.gateway;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import reactor.util.function.Tuple2;
import reactor.util.function.Tuples;

/**
 * 챗봇 스트리밍(#635): Gateway가 ai의 SSE를 모아 두지 않고 조각마다 바로 넘기는지.
 * Gateway는 text/event-stream을 조각마다 flush하고(spring.cloud.gateway streaming-media-types 기본값),
 * 라우트 응답 시간 제한(20초)은 응답 헤더가 올 때까지만 잰다 (NettyRoutingFilter) → 설정을 바꾸지 않는다.
 * ai가 붙이는 X-Accel-Buffering: no도 그대로 넘겨야 운영 Nginx(/api/ 경로는 기본 버퍼링)가 조각을 모으지 않는다
 */
class ChatbotStreamRouteIntegrationTest extends GatewayIntegrationTest {

  private static final String PATH = "/api/v1/chatbot/messages/stream";

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registerProperties(registry, Map.of());
  }

  @Test
  @DisplayName("SSE 조각은 서비스가 보내는 대로 바로 도착하고, Nginx 버퍼링을 끄는 X-Accel-Buffering 헤더도 그대로 넘어간다")
  void streamsWithoutBuffering() {
    String body = "event:products\ndata:{\"products\":[]}\n\n"
        + "event:delta\ndata:{\"text\":\"그늘 \"}\n\n"
        + "event:delta\ndata:{\"text\":\"몬스테라\"}\n\n"
        + "event:done\ndata:{\"answer\":\"그늘 몬스테라\"}\n\n";
    // 본문을 4조각으로 나눠 3초에 걸쳐 보냄
    SERVICES.stubFor(post(urlEqualTo(PATH)).willReturn(aResponse()
        .withStatus(200)
        .withHeader(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE)
        .withHeader("X-Accel-Buffering", "no")
        .withBody(body)
        .withChunkedDribbleDelay(4, 3_000)));

    long startedAt = System.nanoTime();
    List<Tuple2<Long, String>> chunks = client.post().uri(PATH)
        .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken(201L, "MEMBER"))
        .accept(MediaType.TEXT_EVENT_STREAM)
        .exchange()
        .expectStatus().isOk()
        .expectHeader().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM)
        // 운영 Nginx는 이 헤더를 보고 이 응답만 모으지 않는다 → Gateway가 지우지 않고 넘겨야 함
        .expectHeader().valueEquals("X-Accel-Buffering", "no")
        .returnResult(String.class)
        .getResponseBody()
        // 조각마다 요청 시작부터 도착까지 (elapsed()는 응답 헤더를 받은 뒤부터라 헤더까지 모아 보내면 못 잡음)
        .map(chunk -> Tuples.of((System.nanoTime() - startedAt) / 1_000_000, chunk))
        .collectList()
        .block(Duration.ofSeconds(15));
    long totalMillis = (System.nanoTime() - startedAt) / 1_000_000;

    assertThat(chunks).hasSizeGreaterThan(1);
    // 첫 조각은 전체 시간보다 한참 먼저 도착해야 함 (모아 두면 첫 조각 시각 ≈ 전체 시간). 둘 다 요청 시작 기준
    long firstArrivedAt = chunks.getFirst().getT1();
    assertThat(totalMillis).isGreaterThanOrEqualTo(2_000);
    assertThat(firstArrivedAt).isLessThan(totalMillis - 1_500);
  }
}
