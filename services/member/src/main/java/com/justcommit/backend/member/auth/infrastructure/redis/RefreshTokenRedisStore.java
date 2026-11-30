package com.justcommit.backend.member.auth.infrastructure.redis;

import com.justcommit.backend.common.security.TokenHash;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.*;

/**
 * Refresh 토큰 Redis 관리 (원문 대신 공통 TokenHash의 SHA-256 해시를 키로)
 * - auth:refresh:{토큰 해시} → "{memberId}:{인증 버전}" (TTL 1일, 읽기 규칙은 RefreshTokenOwner)
 * - auth:refresh-set:{memberId} → 그 회원의 토큰 해시 Set (모든 기기 끊기에 사용)
 * 쓰기는 Lua 하나로 실행한다. 저장은 Set → 키, 삭제는 키 → Set 순서라 중간에 실패해도 살아 있는 토큰이 목록에서 빠지지 않는다.
 * 한계: 만료된 해시가 Set에 남을 수 있다 (정리 방식은 사용량을 보고 정함)
 */
@Component
@RequiredArgsConstructor
public class RefreshTokenRedisStore {

  // 키: auth:refresh:{토큰 해시}, 값: "{memberId}:{인증 버전}"
  private static final String REFRESH_KEY = "auth:refresh:%s";
  private static final String REFRESH_SET_KEY = "auth:refresh-set:%s";

  // KEYS[1] = Set 키, KEYS[2] = Refresh 키 / ARGV[1] = 해시, ARGV[2] = 값("{memberId}:{인증 버전}"), ARGV[3] = TTL(초)
  private static final RedisScript<Long> SAVE_SCRIPT = new DefaultRedisScript<>("""
      redis.call('SADD', KEYS[1], ARGV[1])
      redis.call('EXPIRE', KEYS[1], ARGV[3])
      redis.call('SET', KEYS[2], ARGV[2], 'EX', ARGV[3])
      return 1
      """, Long.class);

  // KEYS[1] = Refresh 키, KEYS[2] = Set 키(읽은 값의 memberId로 만든 키) / ARGV[1] = 밖에서 읽은 값 원문, ARGV[2] = 해시
  // 값 원문이 그대로일 때만 삭제하고 그 값을 반환. 그 사이 지워졌거나 바뀌었으면 아무것도 하지 않고 nil
  private static final RedisScript<String> TAKE_SCRIPT = new DefaultRedisScript<>("""
      local current = redis.call('GET', KEYS[1])
      if current ~= ARGV[1] then
        return nil
      end
      redis.call('DEL', KEYS[1])
      redis.call('SREM', KEYS[2], ARGV[2])
      return current
      """, String.class);

  // KEYS[1] = Set 키, KEYS[2..] = 삭제 후보의 Refresh 키 / ARGV = 후보마다 (해시, 밖에서 읽은 값 원문) 순서
  // 읽은 뒤 값이 바뀌었으면(그 사이 꺼내졌거나 다른 값) 건드리지 않는다
  private static final RedisScript<Long> DELETE_OLDER_SCRIPT = new DefaultRedisScript<>("""
      local deleted = 0
      for i = 2, #KEYS do
        local hash = ARGV[(i - 1) * 2 - 1]
        local value = ARGV[(i - 1) * 2]
        if redis.call('GET', KEYS[i]) == value then
          redis.call('DEL', KEYS[i])
          redis.call('SREM', KEYS[1], hash)
          deleted = deleted + 1
        end
      end
      return deleted
      """, Long.class);

  private final StringRedisTemplate redisTemplate;

  // 새 Refresh 토큰 저장 (로그인 · 소셜 로그인 · 소셜 가입 · 재발급 모두 RefreshTokenIssuer를 거쳐 여기로)
  public void save(String refreshToken, Long memberId, int tokenVersion, Duration ttl) {
    String hash = TokenHash.sha256Hex(refreshToken);
    String value = new RefreshTokenOwner(memberId, tokenVersion).toValue();
    redisTemplate.execute(SAVE_SCRIPT, List.of(setKey(memberId), refreshKey(hash)),
        hash, value, String.valueOf(ttl.toSeconds()));
  }

  // 재발급: 잠글 회원을 찾기 위해 값을 읽기만 한다 (삭제 없음)
  // 실제 사용 여부 · 인증 버전 판단은 잠금 뒤 findAndDelete 결과로 한다
  public Optional<RefreshTokenOwner> findOwner(String refreshToken) {
    String value = redisTemplate.opsForValue().get(refreshKey(TokenHash.sha256Hex(refreshToken)));
    return RefreshTokenOwner.parse(value);
  }

  // 재발급: 토큰을 꺼내며 삭제. 동시에 같은 토큰으로 두 요청이 와도 한 요청만 주인(memberId · 인증 버전)을 얻음
  // 읽은 값이 형식에 맞지 않으면(옛 형식 포함) 없음으로 보고 지우지 않음
  public Optional<RefreshTokenOwner> findAndDelete(String refreshToken) {
    String hash = TokenHash.sha256Hex(refreshToken);
    String refreshKey = refreshKey(hash);
    String value = redisTemplate.opsForValue().get(refreshKey);
    Optional<RefreshTokenOwner> owner = RefreshTokenOwner.parse(value);
    if (owner.isEmpty()) {
      return Optional.empty();
    }
    String taken = redisTemplate.execute(TAKE_SCRIPT,
        List.of(refreshKey, setKey(owner.get().memberId())), value, hash);
    return taken == null ? Optional.empty() : owner;
  }

  // 로그아웃: 재발급과 같은 방식으로 삭제 (없는 토큰이면 아무것도 하지 않음)
  public void delete(String refreshToken) {
    findAndDelete(refreshToken);
  }


  /**
   * 그 회원의 Refresh 중 인증 버전이 tokenVersion보다 작은 것만 삭제한다 (#409 폐기 처리).
   * 폐기 직후 새 버전으로 발급된 Refresh는 남는다. 조회 이후 저장된 토큰은 대상에 포함되지 않는다.
   * 형식이 맞지 않는 값(옛 형식 포함)은 건드리지 않는다: 재발급에서 이미 거절되고 TTL로 만료된다.
   * 1회만 시도한다. 실패해도 재발급의 버전 비교가 옛 Refresh를 막으므로 남은 키는 TTL로 만료된다.
   *
   * @return 삭제한 토큰 수
   */
  public int deleteOlderVersions(Long memberId, int tokenVersion) {
    String setKey = setKey(memberId);
    Set<String> hashes = redisTemplate.opsForSet().members(setKey);
    if (hashes == null || hashes.isEmpty()) {
      return 0;
    }
    List<String> hashList = List.copyOf(hashes);
    List<String> values = redisTemplate.opsForValue()
        .multiGet(hashList.stream().map(RefreshTokenRedisStore::refreshKey).toList());

    List<String> keys = new ArrayList<>();
    List<String> args = new ArrayList<>();
    keys.add(setKey);
    for (int i = 0; i < hashList.size(); i++) {
      String value = values == null ? null : values.get(i);
      Optional<RefreshTokenOwner> owner = RefreshTokenOwner.parse(value);
      if (owner.isPresent() && owner.get().memberId() == memberId && owner.get().tokenVersion() < tokenVersion) {
        keys.add(refreshKey(hashList.get(i)));
        args.add(hashList.get(i));
        args.add(value);
      }
    }
    if (args.isEmpty()) {
      return 0;
    }
    Long count = redisTemplate.execute(DELETE_OLDER_SCRIPT, keys, args.toArray());
    return count == null ? 0 : count.intValue();
  }

  private static String refreshKey(String hash) {
    return String.format(REFRESH_KEY, hash);
  }

  private static String setKey(long memberId) {
    return String.format(REFRESH_SET_KEY, memberId);
  }
}
