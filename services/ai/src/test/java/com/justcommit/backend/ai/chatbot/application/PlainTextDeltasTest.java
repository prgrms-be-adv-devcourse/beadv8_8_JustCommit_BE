package com.justcommit.backend.ai.chatbot.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PlainTextDeltasTest {

    @Test
    @DisplayName("[#635] 두 조각에 걸친 ** · __도 지우고, 이어 붙인 글이 전체 답변의 plainText와 같다")
    void stripsMarkdownAcrossChunks() {
        List<String> chunks = List.of("\n 그늘 ", "몬스테라를 *", "*추천*", "*해요. __물", "은 적게_", "_*");
        PlainTextDeltas deltas = new PlainTextDeltas();
        StringBuilder shown = new StringBuilder();
        for (String chunk : chunks) {
            String text = deltas.next(chunk);
            assertThat(text).doesNotContain("**", "__");
            shown.append(text);
        }
        shown.append(deltas.flush());

        String raw = String.join("", chunks);
        assertThat(shown.toString()).isEqualTo(ChatbotService.plainText(raw))
                .isEqualTo("그늘 몬스테라를 추천해요. 물은 적게*");
    }

    @Test
    @DisplayName("[#635] 첫 글자 앞 공백만 있는 조각은 보내지 않는다")
    void skipsLeadingWhitespace() {
        PlainTextDeltas deltas = new PlainTextDeltas();

        assertThat(deltas.next("\n\n")).isEmpty();
        assertThat(deltas.next(" 안녕")).isEqualTo("안녕");
        assertThat(deltas.next(" 하세요")).isEqualTo(" 하세요");
    }
}
