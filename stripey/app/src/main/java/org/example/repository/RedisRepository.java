package org.example.repository;

import java.util.List;

import org.example.config.Config;

import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;

public class RedisRepository {

    private final JedisPool jedisPool = Config.getJedisPool();

    public record IdempotencyResult(Status status, String cachedResponse) {
        public enum Status { ACQUIRED, IN_PROGRESS, COMPLETED }
    }

    // Atomic Lua: Only sets lock if key doesn't exist. Stores "PROCESSING:<lockToken>"
    private static final String LUA_TRY_ACQUIRE = """
        local key = KEYS[1]
        local lock_val = ARGV[1] -- 'PROCESSING:' .. lockToken
        local ttl = tonumber(ARGV[2])

        local val = redis.call('GET', key)
        if not val then
            redis.call('SET', key, lock_val, 'EX', ttl)
            return 'ACQUIRED'
        elseif string.sub(val, 1, 11) == 'PROCESSING:' then
            return 'IN_PROGRESS'
        else
            -- It's the cached response from a previous successful completion
            return val
        end
    """;

    // Atomic Fencing Lua: Only updates to completed JSON if the lockToken still matches!
    private static final String LUA_SAFE_COMPLETE = """
        local key = KEYS[1]
        local expected_lock = ARGV[1] -- 'PROCESSING:' .. lockToken
        local completed_json = ARGV[2]
        local ttl = tonumber(ARGV[3])

        local current = redis.call('GET', key)
        if current == expected_lock then
            redis.call('SET', key, completed_json, 'EX', ttl)
            return 1 -- SUCCESS: Token matches, safe to complete
        else                                
            return 0 -- FAILED: Lock expired or taken by another worker!
        end
    """;


    public IdempotencyResult tryAcquire(String userId, String idempotencyKey, String lockToken, int lockTtlSeconds) {
        String redisKey = "idempotency:" + userId + ":" + idempotencyKey;
        String lockVal = "PROCESSING:" + lockToken;

        try (Jedis jedis = jedisPool.getResource()) {
            Object result = jedis.eval(
                LUA_TRY_ACQUIRE,
                List.of(redisKey),
                List.of(lockVal, String.valueOf(lockTtlSeconds))
            );

            String strResult = result.toString();
            if ("ACQUIRED".equals(strResult)) {
                return new IdempotencyResult(IdempotencyResult.Status.ACQUIRED, null);
            } else if ("IN_PROGRESS".equals(strResult)) {
                return new IdempotencyResult(IdempotencyResult.Status.IN_PROGRESS, null);
            } else {
                return new IdempotencyResult(IdempotencyResult.Status.COMPLETED, strResult);
            }
        }
    }

    public boolean saveCompletedSafe(String userId, String idempotencyKey, String lockToken, String responseJson, int ttlSeconds) {
        String redisKey = "idempotency:" + userId + ":" + idempotencyKey;
        String expectedLock = "PROCESSING:" + lockToken;

        try (Jedis jedis = jedisPool.getResource()) {
            Object res = jedis.eval(
                LUA_SAFE_COMPLETE,
                List.of(redisKey),
                List.of(expectedLock, responseJson, String.valueOf(ttlSeconds))
            );
            return Long.valueOf(1).equals(res);
        }
    }

    public void markCompletedByWebhook(String userId, String idempotencyKey, String responseJson, int ttlSeconds) {
        String redisKey = "idempotency:" + userId + ":" + idempotencyKey;
        try (Jedis jedis = jedisPool.getResource()) {
            jedis.setex(redisKey, ttlSeconds, responseJson);
        }
    }

    public boolean isRateLimited(String userId, int maxRequests, int windowSeconds) {
        String key = "ratelimit:" + userId;
        try (Jedis jedis = jedisPool.getResource()) {
            long current = jedis.incr(key);
            if (current == 1) {
                jedis.expire(key, windowSeconds);
            }
            return current > maxRequests;
        }
    }
}
    