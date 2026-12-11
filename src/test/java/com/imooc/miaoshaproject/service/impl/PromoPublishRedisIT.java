package com.imooc.miaoshaproject.service.impl;

import com.imooc.miaoshaproject.config.RedisConfig;
import com.imooc.miaoshaproject.dao.PromoDOMapper;
import com.imooc.miaoshaproject.dataobject.PromoDO;
import com.imooc.miaoshaproject.error.BusinessException;
import com.imooc.miaoshaproject.service.ItemService;
import com.imooc.miaoshaproject.service.model.ItemModel;
import io.lettuce.core.RedisURI;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

/** 只连接显式指定的隔离 Redis；验证真实 Lua 命令不会在重发时覆盖库存。 */
public class PromoPublishRedisIT {
    private LettuceConnectionFactory factory;
    private RedisTemplate redis;
    private int promoId;
    private int itemId;
    private List<String> keys;
    private boolean ownsKeys;

    @Before
    public void connect() {
        String url = System.getenv("MIAOSHA_PROMO_IT_REDIS_URL");
        assumeTrue("需要隔离 Redis 地址", url != null && !url.isEmpty());
        RedisURI uri = RedisURI.create(url);
        RedisStandaloneConfiguration server = new RedisStandaloneConfiguration(uri.getHost(), uri.getPort());
        server.setDatabase(uri.getDatabase());
        if (uri.getPassword() != null) server.setPassword(RedisPassword.of(uri.getPassword()));
        factory = new LettuceConnectionFactory(server);
        factory.afterPropertiesSet();
        redis = new RedisConfig().redisTemplate(factory);
        redis.afterPropertiesSet();
        promoId = ThreadLocalRandom.current().nextInt(700000000, 800000000);
        itemId = promoId + 1;
        keys = Arrays.asList("promo_published_" + promoId, "promo_item_stock_" + itemId,
                "promo_door_count_" + promoId, "promo_item_stock_invalid_" + itemId);
        for (String key : keys) assertFalse("隔离 Redis 已有测试键", redis.hasKey(key));
        ownsKeys = true;
    }

    @After
    public void cleanup() {
        try {
            if (ownsKeys) redis.delete(keys);
        } finally {
            if (factory != null) factory.destroy();
        }
    }

    @Test
    public void firstPublishIsAtomicAndRepeatPreservesDebitedStock() throws Exception {
        PromoServiceImpl service = service();
        assertEquals("published", service.publishPromo(promoId));
        assertEquals(10, redis.opsForValue().get(keys.get(1)));
        assertEquals(50, redis.opsForValue().get(keys.get(2)));
        redis.opsForValue().set(keys.get(1), 9);
        assertEquals("already-published", service.publishPromo(promoId));
        assertEquals(9, redis.opsForValue().get(keys.get(1)));
        redis.delete(keys.get(0));
        try {
            service.publishPromo(promoId);
            fail("缺少发布标记的残留键必须阻止重发");
        } catch (BusinessException expected) {
            assertEquals(9, redis.opsForValue().get(keys.get(1)));
        }
    }

    /** 两个服务实例同时首发时，只有一个真正写入，其余只看到完整状态。 */
    @Test
    public void concurrentPublishOnlyInitializesOnce() throws Exception {
        PromoServiceImpl first = service();
        PromoServiceImpl second = service();
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<String> left = workers.submit(() -> { start.await(); return first.publishPromo(promoId); });
            Future<String> right = workers.submit(() -> { start.await(); return second.publishPromo(promoId); });
            start.countDown();
            String a = left.get(5, TimeUnit.SECONDS);
            String b = right.get(5, TimeUnit.SECONDS);
            assertTrue(("published".equals(a) && "already-published".equals(b))
                    || ("already-published".equals(a) && "published".equals(b)));
            assertEquals(10, redis.opsForValue().get(keys.get(1)));
            assertEquals(50, redis.opsForValue().get(keys.get(2)));
        } finally {
            workers.shutdownNow();
        }
    }

    private PromoServiceImpl service() throws Exception {
        PromoDO promo = new PromoDO();
        promo.setId(promoId);
        promo.setItemId(itemId);
        promo.setStartDate(new Date(System.currentTimeMillis() + 3600000));
        promo.setEndDate(new Date(System.currentTimeMillis() + 7200000));
        ItemModel item = new ItemModel();
        item.setId(itemId);
        item.setStock(10);
        PromoServiceImpl service = new PromoServiceImpl();
        set(service, "promoDOMapper", Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{PromoDOMapper.class}, (proxy, method, args) -> promo));
        set(service, "itemService", Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{ItemService.class}, (proxy, method, args) -> item));
        set(service, "redisTemplate", redis);
        return service;
    }

    private void set(Object target, String name, Object value) throws Exception {
        Field field = PromoServiceImpl.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
