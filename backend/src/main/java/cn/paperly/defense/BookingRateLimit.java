package cn.paperly.defense;

import cn.paperly.common.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

@Component
class BookingRateLimit {
    private static final Logger log = LoggerFactory.getLogger(BookingRateLimit.class);
    private static final DefaultRedisScript<Long> LIMIT = new DefaultRedisScript<>("""
            local user = tonumber(redis.call('GET', KEYS[1]) or '0')
            local total = tonumber(redis.call('GET', KEYS[2]) or '0')
            if user >= tonumber(ARGV[1]) or total >= tonumber(ARGV[2]) then
                return 0
            end
            for _, key in ipairs(KEYS) do
                if redis.call('INCR', key) == 1 then
                    redis.call('EXPIRE', key, ARGV[3])
                end
            end
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final String perUser;
    private final String total;
    private final String window;

    BookingRateLimit(StringRedisTemplate redis, @Value("${paperly.defense.rate-limit.per-user}") int perUser,
                     @Value("${paperly.defense.rate-limit.total}") int total,
                     @Value("${paperly.defense.rate-limit.window-seconds}") int window) {
        if (perUser < 1 || total < 1 || window < 1) throw new IllegalArgumentException("Defense rate limits must be positive");
        this.redis = redis;
        this.perUser = Integer.toString(perUser);
        this.total = Integer.toString(total);
        this.window = Integer.toString(window);
    }

    void check(UUID studentId) {
        Long allowed;
        try {
            allowed = redis.execute(LIMIT, List.of("paperly:{defense-book}:student:" + studentId,
                    "paperly:{defense-book}:total"), perUser, total, window);
        } catch (DataAccessException error) {
            log.warn("Defense booking rate limit unavailable", error);
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "DEFENSE_RATE_LIMIT_UNAVAILABLE", "预约服务暂时不可用，请稍后重试");
        }
        if (!Long.valueOf(1).equals(allowed)) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "DEFENSE_RATE_LIMITED", "预约请求过于频繁，请稍后重试");
        }
    }
}
