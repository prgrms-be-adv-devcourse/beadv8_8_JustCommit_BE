package com.justcommit.backend.product.review.infrastructure;

import com.justcommit.backend.product.image.application.ImageData;
import com.justcommit.backend.product.review.application.ReviewEngineException;
import com.justcommit.backend.product.review.application.SecondOpinionIdentifier;
import com.justcommit.backend.product.review.domain.SecondOpinionCandidate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.util.StringUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

// Pl@ntNet 식별 API v2 (POST /v2/identify/{project}, #704). 한 상품의 사진을 한 번에 보냄 (같은 개체, 최대 5장, jpg · png만)
// 2차 확인이라 재시도하지 않음: 실패 · 하루 한도 초과(429) · 응답 해석 불가는 ReviewEngineException → 관리자 확인 그대로
// 404 "Species not found"(식물이 아니라고 봄)는 후보 없음
@Component
public class PlantNetClient implements SecondOpinionIdentifier {

    static final int MAX_IMAGES = 5;
    static final int MAX_RESULTS = 5;
    private static final Set<String> SUPPORTED_TYPES = Set.of(MediaType.IMAGE_JPEG_VALUE, MediaType.IMAGE_PNG_VALUE);

    private final RestClient restClient;
    private final String apiKey;
    private final String project;
    private final boolean configured;

    @Autowired
    public PlantNetClient(RestClient.Builder builder,
                          @Value("${custom.review.plantnet.base-url:https://my-api.plantnet.org}") String baseUrl,
                          @Value("${custom.review.plantnet.api-key:}") String apiKey,
                          @Value("${custom.review.plantnet.project:all}") String project,
                          @Value("${custom.review.plantnet.connect-timeout:3s}") Duration connectTimeout,
                          @Value("${custom.review.plantnet.read-timeout:15s}") Duration readTimeout) {
        this(builder.requestFactory(requestFactory(connectTimeout, readTimeout)), baseUrl, apiKey, project);
    }

    // 테스트: MockRestServiceServer를 붙인 builder를 그대로 씀
    PlantNetClient(RestClient.Builder builder, String baseUrl, String apiKey, String project) {
        this.restClient = builder.baseUrl(baseUrl).build();
        this.apiKey = apiKey;
        this.project = project;
        this.configured = StringUtils.hasText(apiKey);
    }

    private static JdkClientHttpRequestFactory requestFactory(Duration connectTimeout, Duration readTimeout) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(connectTimeout).build());
        factory.setReadTimeout(readTimeout);
        return factory;
    }

    @Override
    public boolean isConfigured() {
        return configured;
    }

    @Override
    public List<SecondOpinionCandidate> identify(List<ImageData> images) {
        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        int index = 0;
        for (ImageData image : images) {
            if (index == MAX_IMAGES || !SUPPORTED_TYPES.contains(image.mediaType())) {
                continue;
            }
            index++;
            body.add("organs", "auto");
            body.add("images", part(image, index));
        }
        if (index == 0) {
            return List.of();   // 보낼 수 있는 사진이 없음 (webp 등) → 2차 확인 없이 관리자 확인
        }
        try {
            JsonNode response = restClient.post()
                    .uri(u -> u.path("/v2/identify/{project}")
                            .queryParam("api-key", apiKey)
                            .queryParam("nb-results", MAX_RESULTS)
                            .queryParam("include-related-images", false)
                            .build(project))
                    .contentType(MediaType.MULTIPART_FORM_DATA)
                    .body(body)
                    .retrieve()
                    .body(JsonNode.class);
            return candidates(response);
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 404) {
                return List.of();
            }
            // 키가 담긴 요청 주소를 남기지 않게 상태 코드만
            throw new ReviewEngineException("Pl@ntNet 요청 실패: " + e.getStatusCode().value());
        } catch (ResourceAccessException e) {
            throw new ReviewEngineException("Pl@ntNet 연결 실패");
        }
    }

    private static HttpEntity<ByteArrayResource> part(ImageData image, int index) {
        String extension = MediaType.IMAGE_PNG_VALUE.equals(image.mediaType()) ? "png" : "jpg";
        ByteArrayResource resource = new ByteArrayResource(image.bytes()) {
            @Override
            public String getFilename() {
                return "image-" + index + "." + extension;
            }
        };
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(image.mediaType()));
        return new HttpEntity<>(resource, headers);
    }

    // results[].score · species.scientificNameWithoutAuthor (점수 높은 순으로 옴)
    static List<SecondOpinionCandidate> candidates(JsonNode response) {
        JsonNode results = response == null ? null : response.get("results");
        if (results == null || !results.isArray()) {
            throw new ReviewEngineException("Pl@ntNet 응답을 해석할 수 없음");
        }
        List<SecondOpinionCandidate> candidates = new ArrayList<>();
        for (JsonNode r : results) {
            JsonNode name = r.path("species").get("scientificNameWithoutAuthor");
            JsonNode score = r.get("score");
            if (name == null || !name.isString() || score == null || !score.isNumber()) {
                throw new ReviewEngineException("Pl@ntNet 응답에 학명 · 점수가 없음");
            }
            candidates.add(new SecondOpinionCandidate(name.stringValue(), score.doubleValue()));
            if (candidates.size() == MAX_RESULTS) {
                break;
            }
        }
        return List.copyOf(candidates);
    }
}
