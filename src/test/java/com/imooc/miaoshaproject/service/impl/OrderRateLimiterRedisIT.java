package com.imooc.miaoshaproject.service.impl;

import com.imooc.miaoshaproject.config.RedisConfig;
import com.imooc.miaoshaproject.error.BusinessException;
import com.imooc.miaoshaproject.error.EmBusinessError;
import io.lettuce.core.RedisURI;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.imooc.miaoshaproject.service.impl.OrderRateLimiter.KEY;
import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/**
 * 通过两个独立连接工厂访问隔离 Redis，验证共享桶和真实命令超时。
 */
public class OrderRateLimiterRedisIT {
    private LettuceConnectionFactory first;
    private LettuceConnectionFactory second;
    private StringRedisTemplate redis;
    private boolean ownsKey;

    @Before
    public void connect() {
        String url = System.getenv("MIAOSHA_RATE_LIMIT_IT_REDIS_URL");
        assumeTrue("需要设置隔离 Redis 的连接地址", url != null && !url.isEmpty());
        RedisURI uri = RedisURI.create(url);
        first = factory(uri);
        second = factory(uri);
        redis = new StringRedisTemplate(first);
        assertFalse("测试库已存在业务限流 Key，请使用隔离 Redis", redis.hasKey(KEY));
        ownsKey = true;
    }

    @After
    public void disconnect() {
        try {
            if (ownsKey && Boolean.TRUE.equals(redis.hasKey(KEY))) {
                redis.delete(KEY);
            }
        } finally {
            if (second != null) {
                second.destroy();
            }
            if (first != null) {
                first.destroy();
            }
        }
    }

    /** 两个独立客户端同时争抢一个桶，合计放行数受共享额度约束。 */
    @Test
    public void independentClientsShareCapacity() throws Exception {
        OrderRateLimiter a = new OrderRateLimiter(redis, true, 1, 2);
        StringRedisTemplate other = new StringRedisTemplate(second);
        other.hasKey(KEY); // 先建连，再计突发窗口。
        OrderRateLimiter b = new OrderRateLimiter(other, true, 1, 2);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<Integer> left = executor.submit(() -> burst(a, start));
            Future<Integer> right = executor.submit(() -> burst(b, start));
            long begin = System.nanoTime();
            start.countDown();
            assertEquals(2, left.get(3, TimeUnit.SECONDS) + right.get(3, TimeUnit.SECONDS));
            assertTrue("突发窗口应短于一个许可的补充时间", elapsedMs(begin) < 1000);
        } finally {
            executor.shutdownNow();
        }
    }

    /** 预置未来时间戳模拟时钟回拨，桶不能提前补充或失效。 */
    @Test
    public void clockRollbackDoesNotRestoreQuotaEarly() throws Exception {
        long future = redis.execute((RedisCallback<Long>) connection -> connection.time()) + 1500;
        redis.opsForHash().put(KEY, "tokens", "0");
        redis.opsForHash().put(KEY, "last_refill_ms", Long.toString(future));
        OrderRateLimiter limiter = new OrderRateLimiter(redis, true, 2, 1);
        assertRejected(limiter, EmBusinessError.RATELIMIT);
        assertEquals(Long.toString(future), redis.opsForHash().get(KEY, "last_refill_ms"));
        assertTrue("过期需覆盖时钟回拨", redis.getExpire(KEY, TimeUnit.MILLISECONDS) > 500);
        Thread.sleep(2100);
        assertFalse(redis.hasKey(KEY));
        limiter.acquire();
    }

    /** 暂停隔离 Redis 处理命令，验证接通后的脚本超时按繁忙处理。 */
    @Test
    public void stalledRedisCommandIsRejectedWithinOneSecond() throws Exception {
        OrderRateLimiter limiter = new OrderRateLimiter(redis, true, 1, 1);
        redis.execute((RedisCallback<Object>) connection -> connection.execute("CLIENT",
                "PAUSE".getBytes(StandardCharsets.US_ASCII), "1300".getBytes(StandardCharsets.US_ASCII)));
        try {
            long begin = System.nanoTime();
            assertRejected(limiter, EmBusinessError.QUEUE_BUSY);
            assertTrue("限流命令超时应在 1 秒内结束", elapsedMs(begin) < 1000);
        } finally {
            Thread.sleep(1400); // 等待暂停结束后再清理，避免干扰后续用例。
        }
    }

    private static LettuceConnectionFactory factory(RedisURI uri) {
        RedisStandaloneConfiguration server = new RedisStandaloneConfiguration(uri.getHost(), uri.getPort());
        server.setDatabase(uri.getDatabase());
        if (uri.getPassword() != null) {
            server.setPassword(RedisPassword.of(uri.getPassword()));
        }
        LettuceClientConfiguration.LettuceClientConfigurationBuilder builder = LettuceClientConfiguration.builder();
        new RedisConfig().orderRateLimitRedisTimeouts().customize(builder);
        LettuceConnectionFactory factory = new LettuceConnectionFactory(server, builder.build());
        factory.afterPropertiesSet();
        return factory;
    }

    private static int burst(OrderRateLimiter limiter, CountDownLatch start) throws Exception {
        start.await();
        int allowed = 0;
        for (int attempt = 0; attempt < 5; attempt++) {
            try {
                limiter.acquire();
                allowed++;
            } catch (BusinessException exception) {
                assertEquals(EmBusinessError.RATELIMIT.getErrCode(), exception.getErrCode());
            }
        }
        return allowed;
    }

    private static void assertRejected(OrderRateLimiter limiter, EmBusinessError reason) throws Exception {
        try {
            limiter.acquire();
            fail("预期拒绝全局许可");
        } catch (BusinessException exception) {
            assertEquals(reason.getErrCode(), exception.getErrCode());
        }
    }

    private static long elapsedMs(long begin) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
    }
}
