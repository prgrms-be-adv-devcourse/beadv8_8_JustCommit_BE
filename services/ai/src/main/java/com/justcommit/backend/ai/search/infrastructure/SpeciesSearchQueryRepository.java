package com.justcommit.backend.ai.search.infrastructure;

import com.pgvector.PGvector;
import java.sql.Types;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

// 품종 의미 검색용 조회 (JDBC). 추천 쿼리(RecommendationQueryRepository)와 같은 방식: 유사도는 1 - 코사인 거리(<=>).
// 질의 벡터는 문자열이 아니라 vector 타입 파라미터(PGvector)로 넘긴다. 문자열 + CAST면 같은 커넥션에서 10번째 실행부터
// 일반 계획이 1536차원 문자열을 행마다 다시 변환해 1 ~ 4ms가 40ms 안팎으로 느려진다 (#698, perf/search-chatbot.md)
@Repository
@RequiredArgsConstructor
public class SpeciesSearchQueryRepository {

    private final JdbcClient jdbcClient;

    public record SimilarSpecies(int speciesId, String name, double similarity) {
    }

    public record ActiveProduct(long productId, int speciesId) {
    }

    /** 품종 이름 일치(#612)에 쓰는 이름 · 학명 · 유통명 원문 */
    public record SpeciesName(int speciesId, String name, String scientificName, String distributionName) {
    }

    /**
     * 질의 벡터와 가까운 품종을 유사도 순으로 limit개. 조인 · 유사도 조건이 ORDER BY 거리 + LIMIT 앞에 있어 HNSW가 아니라
     * 전체 비교(Seq Scan)로 돈다. 품종 215개라 몇 ms이고 결과도 정확하다 (#636 EXPLAIN, perf/search-chatbot.md 「HNSW 확인」).
     * 품종 이름은 프로필(species_profile)에서 읽고, 프로필이 없는 벡터는 뺀다.
     *
     * <p>nameMatched(질문에 이름이 들어 있는 품종 → 맞은 이름 길이, #612, SpeciesNameMatcher.match)는 최소 유사도 아래여도 넣고,
     * 맞은 이름이 긴 품종부터 맨 앞에 둔다(같은 길이 · 이름 불일치는 유사도 순). LIMIT 전에 정렬해야 이름 일치 품종이 limit보다 많아도
     * 긴 이름이 잘리지 않는다. 질의 벡터처럼 배열도 타입 있는 파라미터로 넘긴다
     */
    public List<SimilarSpecies> findSimilarSpecies(float[] queryVector, double minSimilarity, int limit,
            Map<Integer, Integer> nameMatched) {
        List<Map.Entry<Integer, Integer>> matched = List.copyOf(nameMatched.entrySet());
        SqlParameterValue ids = new SqlParameterValue(Types.ARRAY,
                matched.stream().map(Map.Entry::getKey).toArray(Integer[]::new));
        SqlParameterValue lengths = new SqlParameterValue(Types.ARRAY,
                matched.stream().map(Map.Entry::getValue).toArray(Integer[]::new));
        return jdbcClient.sql("""
                        SELECT s.id AS species_id, p.name, 1 - (s.embedding <=> :v) AS similarity
                        FROM species_vector_store s
                        JOIN species_profile p ON p.species_id = s.id
                        LEFT JOIN unnest(CAST(:nameMatchedIds AS int[]), CAST(:nameMatchedLengths AS int[])) AS m(species_id, name_length)
                            ON m.species_id = s.id
                        WHERE 1 - (s.embedding <=> :v) >= :minSimilarity OR m.species_id IS NOT NULL
                        ORDER BY COALESCE(m.name_length, 0) DESC, s.embedding <=> :v
                        LIMIT :limit
                        """)
                .param("v", new PGvector(queryVector))
                .param("minSimilarity", minSimilarity)
                .param("nameMatchedIds", ids)
                .param("nameMatchedLengths", lengths)
                .param("limit", limit)
                .query(SimilarSpecies.class)
                .list();
    }

    /**
     * 품종 프로필의 이름 · 학명 · 유통명 (Flyway 시드라 실행 중에 안 바뀜, SpeciesNameMatcher가 한 번 읽어 둠).
     * 벡터가 아직 없는 품종도 읽고, 벡터가 없으면 findSimilarSpecies의 조인에서 빠진다
     */
    public List<SpeciesName> findSpeciesNames() {
        return jdbcClient.sql("""
                        SELECT species_id, name, scientific_name, distribution_name
                        FROM species_profile
                        ORDER BY species_id
                        """)
                .query(SpeciesName.class)
                .list();
    }

    /** 품종마다 판매 중(ACTIVE · 숨김 아님) 상품을 product_id 내림차순(최신)으로 최대 perSpecies개 */
    public List<ActiveProduct> findActiveProducts(Collection<Integer> speciesIds, int perSpecies) {
        if (speciesIds.isEmpty()) {
            return List.of();
        }
        return jdbcClient.sql("""
                        SELECT product_id, species_id FROM (
                            SELECT product_id, species_id,
                                   ROW_NUMBER() OVER (PARTITION BY species_id ORDER BY product_id DESC) AS rn
                            FROM product_snapshot
                            WHERE species_id IN (:speciesIds) AND status = 'ACTIVE' AND NOT hidden
                        ) ranked
                        WHERE rn <= :perSpecies
                        ORDER BY species_id, product_id DESC
                        """)
                .param("speciesIds", speciesIds)
                .param("perSpecies", perSpecies)
                .query(ActiveProduct.class)
                .list();
    }
}
