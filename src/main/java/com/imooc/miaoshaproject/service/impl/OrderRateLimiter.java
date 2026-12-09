package com.imooc.miaoshaproject.service.impl;

import com.imooc.miaoshaproject.error.BusinessException;
import com.imooc.miaoshaproject.error.EmBusinessError;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 应用实例共用的下单准入限流器，成功取得许可后才允许访问订单流水。
 */
@Component
public class OrderRateLimiter {
    static final String KEY = "miaosha:rate-limit:order:create";
    private static final Logger LOG = LoggerFactory.getLogger(OrderRateLimiter.class);
    private static final int FAILURE_LOG_INTERVAL = 100;

    private final StringRedisTemplate redis;
    private final DefaultRedisScript<Long> script = new DefaultRedisScript<>();
    private final String rate;
    private final String capacity;
    private final AtomicLong redisFailures = new AtomicLong();

    public OrderRateLimiter(StringRedisTemplate redis,
                            @Value("${miaosha.global-rate-limit-enabled:false}") boolean enabled,
                            @Value("${miaosha.global-rate-limit-rate:6}") int rate,
                            @Value("${miaosha.global-rate-limit-capacity:2}") int capacity) {
        if (enabled && (rate <= 0 || capacity <= 0)) {
            throw new IllegalArgumentException("全局限流的速率和桶容量必须为正整数");
        }
        this.redis = redis;
        this.rate = Integer.toString(rate);
        this.capacity = Integer.toString(capacity);
        script.setLocation(new ClassPathResource("redis/rate-limit.lua"));
        script.setResultType(Long.class);
    }

    /**
     * 尝试消耗一个共享许可。额度耗尽或 Redis 未确认结果时，返回可重试的业务失败。
     */
    public void acquire() throws BusinessException {
        Long decision;
        try {
            decision = redis.execute(script, Collections.singletonList(KEY), rate, capacity);
        } catch (DataAccessException exception) {
            // 超时后脚本可能已经扣除许可，禁止再次执行来猜测原请求的结果。
            LOG.debug("下单限流脚本调用失败", exception);
            throw redisUnavailable(exception.getClass().getSimpleName());
        }
        if (Long.valueOf(1L).equals(decision)) {
            LOG.debug("全局下单限流 outcome=allowed");
            return;
        }
        if (Long.valueOf(0L).equals(decision)) {
            LOG.debug("全局下单限流 outcome=limited");
            throw new BusinessException(EmBusinessError.RATELIMIT);
        }
        throw redisUnavailable("invalid-script-result");
    }

    private BusinessException redisUnavailable(String reason) {
        LOG.debug("全局下单限流 outcome=redis_error");
        long failures = redisFailures.incrementAndGet();
        if (failures == 1 || failures % FAILURE_LOG_INTERVAL == 0) {
            LOG.warn("全局下单限流 Redis 不可用，累计拒绝 {} 次，原因 {}", failures, reason);
        }
        return new BusinessException(EmBusinessError.QUEUE_BUSY);
    }
}
