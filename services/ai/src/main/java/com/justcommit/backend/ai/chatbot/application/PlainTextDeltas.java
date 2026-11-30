package com.justcommit.backend.ai.chatbot.application;

/**
 * 스트리밍 조각에서 마크다운 강조(**, __)를 지운다 (#635). 기존 API의 {@link ChatbotService#plainText}와 같은 규칙.
 * 「**」가 두 조각에 걸쳐 올 수 있어서(「추천해요*」 + 「*」) 끝에 붙은 * · _ 는 다음 조각이 올 때까지 남겨 둔다.
 * 첫 글자 앞 공백 · 줄바꿈도 지운다 (전체 답변은 strip하므로 화면이 같게).
 * 한 요청 안에서만 쓰는 상태 객체라 스레드 안전하지 않다
 */
final class PlainTextDeltas {

    private final StringBuilder pending = new StringBuilder();
    private boolean started;

    /** 이번에 화면에 보낼 글 (빈 문자열이면 보내지 않음) */
    String next(String chunk) {
        pending.append(chunk);
        String text = strip(pending.toString());
        int cut = text.length();
        while (cut > 0 && (text.charAt(cut - 1) == '*' || text.charAt(cut - 1) == '_')) {
            cut--;
        }
        pending.setLength(0);
        pending.append(text, cut, text.length());
        return leading(text.substring(0, cut));
    }

    /** 스트림이 끝났을 때 남겨 둔 글 */
    String flush() {
        String rest = strip(pending.toString());
        pending.setLength(0);
        return leading(rest);
    }

    private static String strip(String text) {
        return text.replace("**", "").replace("__", "");
    }

    private String leading(String text) {
        if (started) {
            return text;
        }
        String trimmed = text.stripLeading();
        started = !trimmed.isEmpty();
        return trimmed;
    }
}
