package com.imooc.miaoshaproject.controller;

import com.imooc.miaoshaproject.controller.viewobject.ItemVO;
import com.imooc.miaoshaproject.error.BusinessException;
import com.imooc.miaoshaproject.service.CacheService;
import com.imooc.miaoshaproject.service.ItemService;
import com.imooc.miaoshaproject.service.PromoService;
import com.imooc.miaoshaproject.service.model.ItemModel;
import com.imooc.miaoshaproject.service.model.PromoModel;
import com.imooc.miaoshaproject.service.impl.ItemServiceImpl;
import org.joda.time.DateTime;
import org.junit.Test;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 验证三个详情缓存模式的查无返回，以及活动库存的实时读取。 */
public class ItemControllerCacheTest {
    @Test
    public void missingItemDoesNotWriteAnyCache() throws Exception {
        for (String mode : new String[]{"none", "redis-only", "multi-level"}) {
            Map<String, Object> values = new HashMap<>();
            ItemController controller = controller(mode, null, values);
            try {
                controller.getItem(9999);
                fail("查无商品应返回业务错误");
            } catch (BusinessException expected) {
                assertEquals("商品不存在", expected.getErrMsg());
            }
            assertTrue("查无商品不能写入缓存", values.isEmpty());
        }
    }

    @Test
    public void activePromoUsesRedisStockAndMissingKeyShowsNotReady() throws Exception {
        ItemModel item = new ItemModel();
        item.setId(42);
        item.setStock(10);
        PromoModel promo = new PromoModel();
        promo.setId(7);
        promo.setStartDate(DateTime.now().minusHours(1));
        promo.setEndDate(DateTime.now().plusHours(1));
        item.setPromoModel(promo);
        Map<String, Object> values = new HashMap<>();
        values.put("promo_item_stock_42", 8);
        ItemController controller = controller("none", item, values);
        ItemVO live = (ItemVO) controller.getItem(42).getData();
        assertEquals(Integer.valueOf(8), live.getStock());
        assertEquals(Integer.valueOf(10), item.getStock());
        values.remove("promo_item_stock_42");
        assertNull(((ItemVO) controller.getItem(42).getData()).getStock());
        promo.setEndDate(DateTime.now().minusSeconds(1));
        ItemVO ended = (ItemVO) controller.getItem(42).getData();
        assertEquals(Integer.valueOf(0), ended.getPromoStatus());
        assertNull(ended.getPromoId());
    }

    @Test
    public void publishRequiresConfiguredTokenAndPost() throws Exception {
        ItemController controller = new ItemController();
        AtomicInteger calls = new AtomicInteger();
        set(controller, "promoService", Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{PromoService.class}, (proxy, method, args) -> {
                    calls.incrementAndGet();
                    return "published";
                }));
        try {
            controller.publishpromo(7, "guess");
            fail("未配置口令必须拒绝");
        } catch (BusinessException expected) {
            assertEquals(0, calls.get());
        }
        set(controller, "promoPublishToken", "secret");
        try {
            controller.publishpromo(7, "wrong");
            fail("错误口令必须拒绝");
        } catch (BusinessException expected) {
            assertEquals(0, calls.get());
        }
        assertEquals("published", controller.publishpromo(7, "secret").getData());
        assertEquals(1, calls.get());
        RequestMapping mapping = ItemController.class.getMethod("publishpromo", Integer.class, String.class)
                .getAnnotation(RequestMapping.class);
        assertArrayEquals(new RequestMethod[]{RequestMethod.POST}, mapping.method());
    }

    @Test
    public void validationCacheWritesOnlyRealItemWithTtl() throws Exception {
        AtomicInteger writes = new AtomicInteger();
        ValueOperations operations = (ValueOperations) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{ValueOperations.class}, (proxy, method, args) -> {
                    if ("get".equals(method.getName())) return null;
                    if ("set".equals(method.getName())) {
                        assertEquals(4, args.length);
                        assertEquals(10L, args[2]);
                        assertEquals(TimeUnit.MINUTES, args[3]);
                        writes.incrementAndGet();
                        return null;
                    }
                    throw new AssertionError(method.getName());
                });
        RedisTemplate redis = new RedisTemplate() {
            @Override public ValueOperations opsForValue() { return operations; }
        };
        ItemModel[] found = {null};
        ItemServiceImpl service = new ItemServiceImpl() {
            @Override public ItemModel getItemById(Integer id) { return found[0]; }
        };
        Field field = ItemServiceImpl.class.getDeclaredField("redisTemplate");
        field.setAccessible(true);
        field.set(service, redis);
        assertNull(service.getItemByIdInCache(9999));
        assertEquals(0, writes.get());
        found[0] = new ItemModel();
        assertSame(found[0], service.getItemByIdInCache(42));
        assertEquals(1, writes.get());
    }

    private ItemController controller(String mode, ItemModel item, Map<String, Object> values) throws Exception {
        ItemController controller = new ItemController();
        set(controller, "cacheMode", mode);
        set(controller, "itemService", Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{ItemService.class}, (proxy, method, args) -> item));
        set(controller, "cacheService", new CacheService() {
            @Override public void setCommonCache(String key, Object value) { values.put(key, value); }
            @Override public Object getFromCommonCache(String key) { return values.get(key); }
        });
        ValueOperations operations = (ValueOperations) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class[]{ValueOperations.class}, (proxy, method, args) -> {
                    if ("get".equals(method.getName())) return values.get(args[0]);
                    if ("set".equals(method.getName())) { values.put((String) args[0], args[1]); return null; }
                    throw new AssertionError(method.getName());
                });
        set(controller, "redisTemplate", new RedisTemplate() {
            @Override public ValueOperations opsForValue() { return operations; }
        });
        return controller;
    }

    private void set(Object target, String name, Object value) throws Exception {
        Field field = ItemController.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
