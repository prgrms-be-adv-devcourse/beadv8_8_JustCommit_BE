package com.justcommit.backend.common.exception;

import com.justcommit.backend.common.client.exception.InternalApiErrorException;
import com.justcommit.backend.common.client.exception.InternalApiResultUnknownException;
import com.justcommit.backend.common.client.exception.InternalApiUnavailableException;
import com.justcommit.backend.common.response.ApiResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    // 각 모듈에서 던진 비즈니스 예외
    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ApiResponse<Void>> handleBusiness(BusinessException e) {
        return toResponse(e.getErrorCode(), e.getMessage());
    }

    // @Valid 검증 실패, @ModelAttribute 바인딩 실패 (예: category=WRONG)
    @ExceptionHandler(BindException.class)
    public ResponseEntity<ApiResponse<Void>> handleBind(BindException e) {
        FieldError fieldError = e.getBindingResult().getFieldError();
        if (fieldError == null) {
            return toResponse(CommonErrorCode.INVALID_FIELD_ERROR);
        }
        String reason = fieldError.isBindingFailure()
                ? "허용되지 않는 값입니다."             // 타입 변환 실패 (enum, 숫자 등)
                : fieldError.getDefaultMessage();     // @NotBlank 등 검증 메시지
        return toResponse(CommonErrorCode.INVALID_FIELD_ERROR, fieldError.getField() + ": " + reason);
    }

    // 요청 본문(JSON) 형식 오류
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiResponse<Void>> handleNotReadable(HttpMessageNotReadableException e) {
        return toResponse(CommonErrorCode.BAD_REQUEST_DATA);
    }

    // 필수 쿼리 파라미터 누락 (@RequestParam(required = true))
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ApiResponse<Void>> handleMissingParameter(MissingServletRequestParameterException e) {
        return toResponse(CommonErrorCode.MISSING_PARAMETER, e.getParameterName() + " 파라미터가 필요합니다.");
    }

    // 필수 요청 헤더 누락 (@RequestHeader(required = true), 예: Idempotency-Key)
    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ApiResponse<Void>> handleMissingHeader(MissingRequestHeaderException e) {
        return toResponse(CommonErrorCode.MISSING_HEADER, e.getHeaderName() + " 헤더가 필요합니다.");
    }

    // 경로 변수, 쿼리 파라미터 타입 불일치 (예: /species/abc)
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiResponse<Void>> handleTypeMismatch(MethodArgumentTypeMismatchException e) {
        return toResponse(CommonErrorCode.TYPE_MISMATCH, e.getName() + " 값의 형식이 올바르지 않습니다.");
    }

    // 존재하지 않는 URL
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ApiResponse<Void>> handleNoResource(NoResourceFoundException e) {
        return toResponse(CommonErrorCode.RESOURCE_NOT_FOUND);
    }

    // 지원하지 않는 HTTP 메서드. 쓸 수 있는 메서드는 Allow 헤더로 알려 줌 (405에는 Allow 필수, RFC 9110)
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleMethodNotAllowed(HttpRequestMethodNotSupportedException e) {
        return toResponse(CommonErrorCode.METHOD_NOT_ALLOWED, e.getHeaders());
    }

    // 지원하지 않는 요청 본문 형식 (예: JSON API에 Content-Type: text/plain)
    // 없으면 아래 Exception 핸들러가 잡아 클라이언트 실수가 500 + 에러 로그가 됨
    // 지원하는 형식을 Accept(PATCH면 Accept-Patch도) 헤더로 알려 줌 (Spring 예외가 만들어 둔 헤더를 그대로 전달)
    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ApiResponse<Void>> handleUnsupportedMediaType(HttpMediaTypeNotSupportedException e) {
        return toResponse(CommonErrorCode.UNSUPPORTED_MEDIA_TYPE, e.getHeaders());
    }

    // 클라이언트가 받을 수 있는 형식(Accept)으로 응답할 수 없음 (예: Accept: text/html)
    // JSON 본문을 붙이면 그 본문도 쓸 수 없으므로 본문 없이 406만 보내고, 응답할 수 있는 형식은 Accept 헤더로 알려 줌
    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<Void> handleNotAcceptable(HttpMediaTypeNotAcceptableException e) {
        return ResponseEntity.status(HttpStatus.NOT_ACCEPTABLE)
                .headers(e.getHeaders())
                .build();
    }

    // 다른 서비스에 연결하지 못함 (재시도해도 안전)
    @ExceptionHandler(InternalApiUnavailableException.class)
    public ResponseEntity<ApiResponse<Void>> handleInternalApiUnavailable(InternalApiUnavailableException e) {
        log.warn("Internal API unavailable: group={}", e.group(), e);
        return toResponse(CommonErrorCode.INTERNAL_API_UNAVAILABLE);
    }

    // 다른 서비스 응답 시간 초과 (처리됐을 수도 있음)
    @ExceptionHandler(InternalApiResultUnknownException.class)
    public ResponseEntity<ApiResponse<Void>> handleInternalApiResultUnknown(InternalApiResultUnknownException e) {
        log.warn("Internal API result unknown: group={}", e.group(), e);
        return toResponse(CommonErrorCode.INTERNAL_API_TIMEOUT);
    }

    // 다른 서비스의 에러 응답을 호출한 쪽이 처리하지 않음
    @ExceptionHandler(InternalApiErrorException.class)
    public ResponseEntity<ApiResponse<Void>> handleInternalApiError(InternalApiErrorException e) {
        if (e.status() == 503) {
            log.warn("Internal API returned 503: group={}", e.group(), e);
            return toResponse(CommonErrorCode.INTERNAL_API_UNAVAILABLE);
        }
        log.error("Unhandled internal API error: group={}, status={}, code={}", e.group(), e.status(), e.code(), e);
        return toResponse(CommonErrorCode.INTERNAL_ERROR);
    }

    // 그 외 예상하지 못한 예외
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnexpected(Exception e) {
        log.error("Unexpected exception", e);
        return toResponse(CommonErrorCode.INTERNAL_ERROR);
    }

    private ResponseEntity<ApiResponse<Void>> toResponse(ErrorCode errorCode) {
        return toResponse(errorCode, errorCode.getMessage());
    }

    // Spring 예외가 만들어 둔 헤더(Allow · Accept 등)를 응답에 그대로 붙일 때
    private ResponseEntity<ApiResponse<Void>> toResponse(ErrorCode errorCode, HttpHeaders headers) {
        return ResponseEntity.status(errorCode.getStatus())
                .headers(headers)
                .body(ApiResponse.error(errorCode));
    }

    private ResponseEntity<ApiResponse<Void>> toResponse(ErrorCode errorCode, String message) {
        return ResponseEntity.status(errorCode.getStatus())
                .body(ApiResponse.error(errorCode, message));
    }
}