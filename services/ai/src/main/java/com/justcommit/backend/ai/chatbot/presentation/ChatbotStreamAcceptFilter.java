package com.justcommit.backend.ai.chatbot.presentation;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 챗봇 스트리밍(#635) 요청의 Accept에 application/json을 덧붙인다.
 * SSE 클라이언트는 보통 {@code Accept: text/event-stream}만 보내는데, 그러면 검색 전 오류(400 · 403 · 404 · 503)의
 * ApiResponse JSON을 만들 수 없어(HttpMediaTypeNotAcceptable) 다른 상태 코드로 바뀐다. 성공 응답은 SseEmitter가
 * text/event-stream으로 정하므로 영향이 없다
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ChatbotStreamAcceptFilter extends OncePerRequestFilter {

    static final String PATH = "/api/v1/chatbot/messages/stream";

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !PATH.equals(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        chain.doFilter(new AcceptJsonRequest(request), response);
    }

    private static final class AcceptJsonRequest extends HttpServletRequestWrapper {

        private final String accept;

        AcceptJsonRequest(HttpServletRequest request) {
            super(request);
            String original = request.getHeader(HttpHeaders.ACCEPT);
            this.accept = original == null || original.isBlank()
                    ? MediaType.ALL_VALUE
                    : original + ", " + MediaType.APPLICATION_JSON_VALUE;
        }

        @Override
        public String getHeader(String name) {
            return HttpHeaders.ACCEPT.equalsIgnoreCase(name) ? accept : super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            return HttpHeaders.ACCEPT.equalsIgnoreCase(name)
                    ? Collections.enumeration(List.of(accept))
                    : super.getHeaders(name);
        }
    }
}
