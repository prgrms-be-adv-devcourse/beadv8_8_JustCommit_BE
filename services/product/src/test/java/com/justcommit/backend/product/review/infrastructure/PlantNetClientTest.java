package com.justcommit.backend.product.review.infrastructure;

import com.justcommit.backend.product.image.application.ImageData;
import com.justcommit.backend.product.review.application.ReviewEngineException;
import com.justcommit.backend.product.review.domain.SecondOpinionCandidate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.queryParam;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.hamcrest.Matchers.startsWith;

class PlantNetClientTest {

    private static final ImageData JPEG = new ImageData(new byte[]{1, 2}, "image/jpeg");

    private MockRestServiceServer server;
    private PlantNetClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        client = new PlantNetClient(builder, "https://plantnet.test", "test-key", "all");
    }

    private static String response(String... speciesAndScores) {
        StringBuilder results = new StringBuilder();
        for (int i = 0; i < speciesAndScores.length; i += 2) {
            if (!results.isEmpty()) results.append(',');
            results.append("{\"score\":").append(speciesAndScores[i + 1])
                    .append(",\"species\":{\"scientificNameWithoutAuthor\":\"").append(speciesAndScores[i]).append("\"}}");
        }
        return "{\"bestMatch\":\"x\",\"results\":[" + results + "]}";
    }

    @Test
    @DisplayName("사진을 multipart로 보내고 후보를 점수 순으로 돌려줌, 키는 api-key 쿼리")
    void identify() {
        server.expect(requestTo(startsWith("https://plantnet.test/v2/identify/all")))
                .andExpect(method(HttpMethod.POST))
                .andExpect(queryParam("api-key", "test-key"))
                .andExpect(queryParam("nb-results", "5"))
                .andRespond(withSuccess(response("Pilea depressa", "0.7764", "Pilea microphylla", "0.1"), MediaType.APPLICATION_JSON));

        List<SecondOpinionCandidate> candidates = client.identify(List.of(JPEG));

        assertThat(candidates).containsExactly(new SecondOpinionCandidate("Pilea depressa", 0.7764),
                new SecondOpinionCandidate("Pilea microphylla", 0.1));
        server.verify();
    }

    @Test
    @DisplayName("404 Species not found(식물 아님)는 후보 없음")
    void notFound() {
        server.expect(requestTo(startsWith("https://plantnet.test/v2/identify/all")))
                .andRespond(withStatus(HttpStatus.NOT_FOUND).body("{\"message\":\"Species not found\"}").contentType(MediaType.APPLICATION_JSON));

        assertThat(client.identify(List.of(JPEG))).isEmpty();
    }

    @Test
    @DisplayName("하루 한도 초과(429) · 서버 오류는 재시도 없이 ReviewEngineException, 메시지에 키가 없음")
    void failureNotRetried() {
        server.expect(ExpectedCount.once(), requestTo(startsWith("https://plantnet.test/v2/identify/all")))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));

        assertThatThrownBy(() -> client.identify(List.of(JPEG)))
                .isInstanceOf(ReviewEngineException.class)
                .hasMessageContaining("429")
                .hasMessageNotContaining("test-key");
        server.verify();
    }

    @Test
    @DisplayName("보낼 수 있는 사진(jpg · png)이 없으면 부르지 않고 후보 없음")
    void unsupportedImages() {
        assertThat(client.identify(List.of(new ImageData(new byte[]{1}, "image/webp")))).isEmpty();
        server.verify();
    }

    @Test
    @DisplayName("응답에 results가 없으면 ReviewEngineException")
    void unreadableResponse() {
        server.expect(requestTo(startsWith("https://plantnet.test/v2/identify/all")))
                .andRespond(withSuccess("{\"bestMatch\":\"x\"}", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.identify(List.of(JPEG))).isInstanceOf(ReviewEngineException.class);
    }

    @Test
    @DisplayName("키가 없으면 isConfigured false")
    void notConfigured() {
        assertThat(new PlantNetClient(RestClient.builder(), "https://plantnet.test", "", "all").isConfigured()).isFalse();
        assertThat(client.isConfigured()).isTrue();
    }
}
