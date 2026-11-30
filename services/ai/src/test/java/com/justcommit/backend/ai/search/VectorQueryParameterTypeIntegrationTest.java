package com.justcommit.backend.ai.search;

import static org.assertj.core.api.Assertions.assertThat;

import com.justcommit.backend.ai.chatbot.infrastructure.ChatSearchRepository;
import com.justcommit.backend.ai.search.infrastructure.SpeciesSearchQueryRepository;
import com.justcommit.backend.common.testcontainers.SharedPostgres;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 벡터 검색 쿼리가 같은 커넥션에서 10번째 실행부터 느려지던 문제 (#698, perf/search-chatbot.md 「vector_search 느린 무리 확인」).
 *
 * <p>PgJDBC는 5번째 실행부터 서버 쪽 준비된 문장을 쓰고, PostgreSQL은 5번 더 실행한 뒤 일반 계획으로 바꾼다.
 * 질의 벡터를 문자열로 넘기면 일반 계획에서 {@code CAST(:v AS vector)}를 행마다 다시 계산한다.
 * 시간은 CI 기계마다 달라 재지 않고, 준비된 문장의 파라미터 타입이 {@code vector}인지(문자열을 변환하지 않는지) 확인한다
 */
@SpringBootTest
@Testcontainers
class VectorQueryParameterTypeIntegrationTest {

    private static final int DIMENSIONS = 1536;
    // PgJDBC prepareThreshold(5) + PostgreSQL 일반 계획 전환(실제 값으로 5번 계획한 뒤)을 넘기는 횟수
    private static final int RUNS = 12;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        SharedPostgres.register(registry);
        registry.add("jwt.public-key", VectorQueryParameterTypeIntegrationTest::newPublicKey);
        registry.add("internal-api.key", () -> "test-internal-key");
        registry.add("spring.ai.openai.api-key", () -> "test-key");
        registry.add("spring.kafka.listener.auto-startup", () -> "false");
    }

    @Autowired JdbcClient jdbcClient;
    @Autowired TransactionTemplate transactionTemplate;
    @Autowired SpeciesSearchQueryRepository speciesRepository;
    @Autowired ChatSearchRepository chatSearchRepository;

    @BeforeEach
    void setUp() {
        jdbcClient.sql("DELETE FROM product_vector_store").update();
        jdbcClient.sql("DELETE FROM product_snapshot").update();
        jdbcClient.sql("DELETE FROM species_vector_store").update();
        insertVector("species_vector_store", 93);
        insertVector("species_vector_store", 62);
        insertVector("product_vector_store", 5001);
        jdbcClient.sql("INSERT INTO product_snapshot (product_id, species_id, seller_id, status, hidden, product_version) "
                + "VALUES (5001, 93, 7, 'ACTIVE', false, 1)").update();
    }

    @Test
    @DisplayName("품종 검색 쿼리를 같은 커넥션에서 12번 실행해도 질의 벡터는 vector 타입 파라미터로 넘긴다")
    void speciesSearchBindsVectorParameter() {
        List<String> types = runOnOneConnection(
                () -> assertThat(speciesRepository.findSimilarSpecies(queryVector(), 0.0, 5, Map.of(62, 4))).hasSize(2),
                "%FROM species_vector_store s%");

        assertThat(types).contains("vector").doesNotContain("character varying", "text");
    }

    @Test
    @DisplayName("챗봇 상품 검색 쿼리를 같은 커넥션에서 12번 실행해도 질의 벡터는 vector 타입 파라미터로 넘긴다")
    void productSearchBindsVectorParameter() {
        List<String> types = runOnOneConnection(
                () -> assertThat(chatSearchRepository.findProducts(queryVector(), 6, 0.0)).hasSize(1),
                "%FROM product_vector_store v%");

        assertThat(types).contains("vector").doesNotContain("character varying", "text");
    }

    // 한 트랜잭션(= 한 커넥션)에서 RUNS번 실행하고, 그 커넥션에 서버 쪽으로 준비된 대상 쿼리의 파라미터 타입을 읽는다
    private List<String> runOnOneConnection(Runnable query, String statementPattern) {
        return transactionTemplate.execute(status -> {
            for (int i = 0; i < RUNS; i++) {
                query.run();
            }
            String types = jdbcClient.sql("""
                            SELECT parameter_types::text FROM pg_prepared_statements
                            WHERE statement LIKE :pattern AND statement NOT LIKE '%pg_prepared_statements%'
                            """)
                    .param("pattern", statementPattern)
                    .query(String.class)
                    .single();
            // "{vector,\"double precision\",integer}" → [vector, double precision, integer]
            return List.of(types.replaceAll("[{}\"]", "").split(","));
        });
    }

    private static float[] queryVector() {
        float[] v = new float[DIMENSIONS];
        v[0] = 1f;
        return v;
    }

    private void insertVector(String table, long id) {
        String values = IntStream.range(0, DIMENSIONS)
                .mapToObj(i -> i == 0 ? "1" : "0")
                .collect(Collectors.joining(",", "[", "]"));
        jdbcClient.sql("INSERT INTO " + table + " (id, content, metadata, embedding) "
                        + "VALUES (:id, 'test', '{}'::json, CAST(:v AS vector))")
                .param("id", id)
                .param("v", values)
                .update();
    }

    private static String newPublicKey() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return Base64.getEncoder().encodeToString(generator.generateKeyPair().getPublic().getEncoded());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
