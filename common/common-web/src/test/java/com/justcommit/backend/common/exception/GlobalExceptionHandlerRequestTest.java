package com.justcommit.backend.common.exception;

import com.justcommit.backend.common.response.ApiResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingRequestHeaderException;

import java.lang.reflect.Method;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class GlobalExceptionHandlerRequestTest {

  private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

  @Test
  @DisplayName("필수 헤더가 없으면 500이 아니라 400 MISSING_HEADER이고 빠진 헤더 이름을 알려 준다")
  void returns400OnMissingHeader() throws Exception {
    MissingRequestHeaderException exception =
        new MissingRequestHeaderException("Idempotency-Key", headerParameter());

    ResponseEntity<ApiResponse<Void>> response = handler.handleMissingHeader(exception);

    assertThat(response.getStatusCode().value()).isEqualTo(400);
    assertThat(response.getBody().code()).isEqualTo("MISSING_HEADER");
    assertThat(response.getBody().message()).contains("Idempotency-Key");
  }

  @Test
  @DisplayName("지원하지 않는 HTTP 메서드면 405 METHOD_NOT_ALLOWED, 쓸 수 있는 메서드는 Allow 헤더로")
  void returns405WithAllowHeader() {
    HttpRequestMethodNotSupportedException exception =
        new HttpRequestMethodNotSupportedException("DELETE", List.of("GET", "POST"));

    ResponseEntity<ApiResponse<Void>> response = handler.handleMethodNotAllowed(exception);

    assertThat(response.getStatusCode().value()).isEqualTo(405);
    assertThat(response.getBody().code()).isEqualTo("METHOD_NOT_ALLOWED");
    assertThat(response.getHeaders().getAllow()).containsExactlyInAnyOrder(HttpMethod.GET, HttpMethod.POST);
  }

  @Test
  @DisplayName("지원하지 않는 Content-Type이면 500이 아니라 415 UNSUPPORTED_MEDIA_TYPE, 지원 형식은 Accept 헤더로")
  void returns415OnUnsupportedMediaType() {
    HttpMediaTypeNotSupportedException exception =
        new HttpMediaTypeNotSupportedException(MediaType.TEXT_PLAIN, List.of(MediaType.APPLICATION_JSON));

    ResponseEntity<ApiResponse<Void>> response = handler.handleUnsupportedMediaType(exception);

    assertThat(response.getStatusCode().value()).isEqualTo(415);
    assertThat(response.getBody().code()).isEqualTo("UNSUPPORTED_MEDIA_TYPE");
    assertThat(response.getHeaders().getAccept()).containsExactly(MediaType.APPLICATION_JSON);
  }

  @Test
  @DisplayName("PATCH 요청의 415는 Accept-Patch 헤더로도 지원 형식을 알려 준다")
  void returns415WithAcceptPatchOnPatchRequest() {
    HttpMediaTypeNotSupportedException exception = new HttpMediaTypeNotSupportedException(
        MediaType.TEXT_PLAIN, List.of(MediaType.APPLICATION_JSON), HttpMethod.PATCH);

    ResponseEntity<ApiResponse<Void>> response = handler.handleUnsupportedMediaType(exception);

    assertThat(response.getStatusCode().value()).isEqualTo(415);
    assertThat(response.getHeaders().getAcceptPatch()).containsExactly(MediaType.APPLICATION_JSON);
  }

  @Test
  @DisplayName("응답할 수 없는 Accept면 500이 아니라 본문 없는 406, 응답 가능한 형식은 Accept 헤더로")
  void returns406WithoutBodyOnNotAcceptable() {
    HttpMediaTypeNotAcceptableException exception =
        new HttpMediaTypeNotAcceptableException(List.of(MediaType.APPLICATION_JSON));

    ResponseEntity<Void> response = handler.handleNotAcceptable(exception);

    assertThat(response.getStatusCode().value()).isEqualTo(406);
    assertThat(response.getBody()).isNull();
    assertThat(response.getHeaders().getAccept()).containsExactly(MediaType.APPLICATION_JSON);
  }

  // 예외를 만들 때 필요한 "어느 메서드의 몇 번째 파라미터인지" 정보 (컨트롤러 메서드 흉내)
  private static MethodParameter headerParameter() throws NoSuchMethodException {
    Method method = GlobalExceptionHandlerRequestTest.class.getDeclaredMethod("sample", String.class);
    return new MethodParameter(method, 0);
  }

  @SuppressWarnings("unused")
  private static void sample(String idempotencyKey) {
  }
}
