package com.justcommit.backend.ai.chatbot.infrastructure;

import com.justcommit.backend.ai.chatbot.application.ChatTurn;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

// 대화 주인 · 대화 기록 (#302, JDBC)
@Repository
@RequiredArgsConstructor
public class ConversationRepository {

    private final JdbcClient jdbcClient;

    /** 대화 주인 회원 ID (없는 대화면 빈 값) */
    public Optional<Long> findOwner(UUID conversationId) {
        return jdbcClient.sql("SELECT member_id FROM chat_conversation WHERE id = :id")
                .param("id", conversationId)
                .query(Long.class)
                .optional();
    }

    public void create(UUID conversationId, long memberId) {
        jdbcClient.sql("INSERT INTO chat_conversation (id, member_id) VALUES (:id, :memberId)")
                .param("id", conversationId)
                .param("memberId", memberId)
                .update();
    }

    /** 최근 limit개 메시지를 오래된 순서로 */
    public List<ChatTurn> findRecentTurns(UUID conversationId, int limit) {
        List<ChatTurn> turns = new ArrayList<>(jdbcClient.sql("""
                        SELECT role, content FROM chat_message
                        WHERE conversation_id = :id
                        ORDER BY id DESC
                        LIMIT :limit
                        """)
                .param("id", conversationId)
                .param("limit", limit)
                .query((rs, rowNum) -> new ChatTurn(ChatTurn.Role.valueOf(rs.getString("role")), rs.getString("content")))
                .list());
        Collections.reverse(turns);
        return turns;
    }

    /**
     * 질문 · 답변 한 쌍을 저장하고 대화의 마지막 시각을 바꾼다. 답변 메시지 ID를 돌려준다 (#635 스트림 끝 이벤트).
     * 트랜잭션 안에서 불러야 한다: 먼저 대화 행을 UPDATE해 잠가, 같은 대화의 다른 저장이 질문 · 답변 사이에 끼지 않게 한다
     * (끼면 ID 순서가 질문 A → 질문 B → 답변 A가 되어 {@link #findRecentTurns}가 섞인 문맥을 읽음)
     */
    public long appendExchange(UUID conversationId, String question, String answer) {
        jdbcClient.sql("UPDATE chat_conversation SET updated_at = now() WHERE id = :id")
                .param("id", conversationId)
                .update();
        jdbcClient.sql("""
                        INSERT INTO chat_message (conversation_id, role, content)
                        VALUES (:id, 'USER', :question)
                        """)
                .param("id", conversationId)
                .param("question", question)
                .update();
        return jdbcClient.sql("""
                        INSERT INTO chat_message (conversation_id, role, content)
                        VALUES (:id, 'ASSISTANT', :answer)
                        RETURNING id
                        """)
                .param("id", conversationId)
                .param("answer", answer)
                .query(Long.class)
                .single();
    }
}
