package com.justcommit.backend.ai.chatbot.application;

import java.util.function.Consumer;

// 답변 생성 LLM (운영: Claude Haiku, 테스트: 가짜 구현). 실패하면 아무 RuntimeException이나 던진다
public interface AnswerGenerator {

    /** 키가 없으면 false: 부르지 않고 고정 문장으로 답한다 (로컬에서 앱은 뜨고 검색은 됨) */
    boolean isConfigured();

    String answer(ChatPrompt prompt);

    /**
     * 답변을 만들어지는 대로 onDelta에 넘기고, 끝나면 전체 답변을 돌려준다 (#635 스트리밍).
     * 조각을 넘긴 뒤에도 실패할 수 있다(잘린 응답 등): 그때도 예외를 던지고, 서비스가 고정 문장으로 바꾼다.
     * onEvent는 글 조각이 없는 이벤트(생각 · ping · 끝)까지 받을 때마다 부른다: 서비스가 조각이 없는 구간에도 연결을 확인한다.
     * onDelta · onEvent가 던진 예외(클라이언트 연결 끊김)는 그대로 밖으로 내보내 LLM 호출을 멈춘다.
     * 기본 구현은 한 번에 받은 답을 조각 하나로 넘긴다 (스트리밍을 못 하는 구현 · 테스트용)
     */
    default String stream(ChatPrompt prompt, Consumer<String> onDelta, Runnable onEvent) {
        String answer = answer(prompt);
        onDelta.accept(answer);
        return answer;
    }
}
