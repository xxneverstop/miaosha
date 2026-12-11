package com.imooc.miaoshaproject.service.impl;

import com.imooc.miaoshaproject.dao.PromoDOMapper;
import com.imooc.miaoshaproject.dataobject.PromoDO;
import com.imooc.miaoshaproject.error.BusinessException;
import com.imooc.miaoshaproject.service.ItemService;
import com.imooc.miaoshaproject.service.model.ItemModel;
import org.joda.time.DateTimeUtils;
import org.junit.After;
import org.junit.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Date;
import java.util.List;

import static org.junit.Assert.*;

/** 验证发布前置条件、脚本结果和活动时间边界。 */
public class PromoPublishServiceTest {
    private static final long NOW = 1733832000000L;

    @After
    public void resetClock() { DateTimeUtils.setCurrentMillisSystem(); }

    @Test
    public void startInclusiveEndExclusive() throws Exception {
        PromoDO promo = promo(NOW, NOW + 1000);
        PromoServiceImpl service = service(promo, 0);
        DateTimeUtils.setCurrentMillisFixed(NOW - 1);
        assertEquals(Integer.valueOf(1), service.getPromoByItemId(42).getStatus());
        DateTimeUtils.setCurrentMillisFixed(NOW);
        assertEquals(Integer.valueOf(2), service.getPromoByItemId(42).getStatus());
        DateTimeUtils.setCurrentMillisFixed(NOW + 1000);
        assertEquals(Integer.valueOf(3), service.getPromoByItemId(42).getStatus());
    }

    @Test
    public void publishReportsFirstRepeatedAndConflictWithoutWritingInService() throws Exception {
        DateTimeUtils.setCurrentMillisFixed(NOW);
        PromoDO promo = promo(NOW + 1000, NOW + 2000);
        assertEquals("published", service(promo, 0).publishPromo(7));
        assertEquals("already-published", service(promo, 1).publishPromo(7));
        try {
            service(promo, -1).publishPromo(7);
            fail("存在残留键必须报冲突");
        } catch (BusinessException expected) {
            assertTrue(expected.getErrMsg().contains("冲突"));
        }
        DateTimeUtils.setCurrentMillisFixed(NOW + 1000);
        try {
            service(promo, 0).publishPromo(7);
            fail("活动开始后不能重新发布");
        } catch (BusinessException expected) {
            assertTrue(expected.getErrMsg().contains("已开始"));
        }
    }

    private PromoServiceImpl service(PromoDO promo, long scriptResult) throws Exception {
        PromoServiceImpl service = new PromoServiceImpl();
        set(service, "promoDOMapper", Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{PromoDOMapper.class}, (proxy, method, args) -> promo));
        ItemModel item = new ItemModel();
        item.setId(42);
        item.setStock(10);
        set(service, "itemService", Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{ItemService.class}, (proxy, method, args) -> item));
        set(service, "redisTemplate", new RedisTemplate<String, Object>() {
            @Override public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                assertEquals(4, keys.size());
                assertEquals("promo_item_stock_42", keys.get(1));
                assertEquals(10, args[1]);
                return (T) Long.valueOf(scriptResult);
            }
        });
        return service;
    }

    private PromoDO promo(long start, long end) {
        PromoDO promo = new PromoDO();
        promo.setId(7);
        promo.setItemId(42);
        promo.setPromoItemPrice(5.0);
        promo.setStartDate(new Date(start));
        promo.setEndDate(new Date(end));
        return promo;
    }

    private void set(Object target, String name, Object value) throws Exception {
        Field field = PromoServiceImpl.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
