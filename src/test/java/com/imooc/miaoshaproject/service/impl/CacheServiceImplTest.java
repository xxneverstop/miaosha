package com.imooc.miaoshaproject.service.impl;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** 验证同 Key 原子加载及不同 Key 的独立性。 */
public class CacheServiceImplTest {
    @Test
    public void concurrentSameKeyLoadsOnce() throws Exception {
        CacheServiceImpl cache = new CacheServiceImpl();
        cache.init();
        ExecutorService workers = Executors.newFixedThreadPool(20);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger loads = new AtomicInteger();
        List<Future<Object>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < 20; i++) {
                futures.add(workers.submit(() -> {
                    start.await();
                    return cache.getOrLoad("item_42", key -> {
                        loads.incrementAndGet();
                        try { Thread.sleep(80); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                        return "商品42";
                    });
                }));
            }
            start.countDown();
            for (Future<Object> future : futures) assertEquals("商品42", future.get(5, TimeUnit.SECONDS));
            assertEquals(1, loads.get());
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    public void differentKeysDoNotWaitForEachOtherAndNullIsNotCached() throws Exception {
        CacheServiceImpl cache = new CacheServiceImpl();
        cache.init();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<Object> first = workers.submit(() -> cache.getOrLoad("item_42", key -> {
                firstStarted.countDown();
                try { releaseFirst.await(3, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return "商品42";
            }));
            assertTrue(firstStarted.await(3, TimeUnit.SECONDS));
            Future<Object> second = workers.submit(() -> cache.getOrLoad("item_43", key -> "商品43"));
            assertEquals("商品43", second.get(1, TimeUnit.SECONDS));
            releaseFirst.countDown();
            assertEquals("商品42", first.get(3, TimeUnit.SECONDS));
            AtomicInteger misses = new AtomicInteger();
            assertNull(cache.getOrLoad("missing", key -> { misses.incrementAndGet(); return null; }));
            assertNull(cache.getOrLoad("missing", key -> { misses.incrementAndGet(); return null; }));
            assertEquals(2, misses.get());
        } finally {
            releaseFirst.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    public void salesUsesSeparateTwoSecondExpiry() throws Exception {
        CacheServiceImpl cache = new CacheServiceImpl();
        cache.init();
        AtomicInteger committedSales = new AtomicInteger(1);
        assertEquals(Integer.valueOf(1), cache.getOrLoadSales("sales_42", key -> committedSales.get()));
        committedSales.set(2);
        assertEquals(Integer.valueOf(1), cache.getOrLoadSales("sales_42", key -> committedSales.get()));
        Thread.sleep(2100);
        assertEquals(Integer.valueOf(2), cache.getOrLoadSales("sales_42", key -> committedSales.get()));
        assertEquals("商品资料缓存不应与销量共用 TTL", "static",
                cache.getOrLoad("item_42", key -> "static"));
    }
}
