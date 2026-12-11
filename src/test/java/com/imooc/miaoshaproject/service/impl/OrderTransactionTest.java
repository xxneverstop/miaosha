package com.imooc.miaoshaproject.service.impl;

import com.imooc.miaoshaproject.dao.OrderDOMapper;
import com.imooc.miaoshaproject.dao.PromoPurchaseMapper;
import com.imooc.miaoshaproject.dao.SequenceDOMapper;
import com.imooc.miaoshaproject.dataobject.SequenceDO;
import com.imooc.miaoshaproject.error.BusinessException;
import com.imooc.miaoshaproject.error.EmBusinessError;
import com.imooc.miaoshaproject.service.ItemService;
import com.imooc.miaoshaproject.service.OrderService;
import com.imooc.miaoshaproject.service.StockLogService;
import com.imooc.miaoshaproject.service.UserService;
import com.imooc.miaoshaproject.service.model.ItemModel;
import com.imooc.miaoshaproject.service.model.PromoModel;
import com.imooc.miaoshaproject.service.model.UserModel;
import org.junit.Test;
import org.joda.time.DateTime;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.fail;

/**
 * 使用 Spring 事务代理和动态代理替身验证订单本地事务的回滚回调。
 *
 * 测试不连接外部数据库或 Redis，而是记录事务开始、写订单、回滚、流水状态标记和 Redis
 * 回补事件，证明 checked exception 与 runtime exception 经过同一条完成回调路径处理。
 */
public class OrderTransactionTest {

    /** 开始后旧快照仍是“未开始”，校验应进入购买资格阶段。 */
    @Test
    public void activeTimeOverridesStaleNotStartedStatus() throws Exception {
        assertPromoTimeGate(DateTime.now().minusHours(1), DateTime.now().plusHours(1), 1, true);
    }

    /** 结束后旧快照仍是“进行中”，不能碰购买资格或库存。 */
    @Test
    public void endedTimeOverridesStaleActiveStatus() throws Exception {
        assertPromoTimeGate(DateTime.now().minusHours(2), DateTime.now().minusHours(1), 2, false);
    }

    private void assertPromoTimeGate(DateTime start, DateTime end, int staleStatus, boolean reachesClaim) throws Exception {
        ItemModel item = new ItemModel();
        item.setId(7);
        PromoModel promo = new PromoModel();
        promo.setId(1);
        promo.setStatus(staleStatus);
        promo.setStartDate(start);
        promo.setEndDate(end);
        item.setPromoModel(promo);
        UserModel user = new UserModel();
        user.setId(23);
        OrderServiceImpl target = new OrderServiceImpl();
        setField(target, "itemService", stub(ItemService.class, (proxy, method, args) -> {
            if ("getItemByIdInCache".equals(method.getName())) return item;
            throw new AssertionError("时间校验前不能扣库存");
        }));
        setField(target, "userService", stub(UserService.class, (proxy, method, args) -> user));
        setField(target, "promoPurchaseMapper", stub(PromoPurchaseMapper.class, (proxy, method, args) -> {
            if (!reachesClaim) throw new AssertionError("活动结束后不能认领资格");
            throw new DuplicateKeyException("证明已通过时间校验");
        }));
        try {
            target.createOrder(23, 7, 1, 1, null);
            fail("预期业务失败");
        } catch (BusinessException expected) {
            assertEquals(reachesClaim ? 30005 : 10001, expected.getErrCode());
        }
    }

    /**
     * checked exception 发生在订单写入后时，数据库事务回滚，流水先标记失败，再执行 Redis 回补。
     */
    @Test
    public void checkedFailureAfterOrderWriteRollsBackAndCompensates() throws Exception {
        assertFailureRollsBack(new BusinessException(EmBusinessError.UNKNOWN_ERROR));
    }

    /**
     * runtime exception 发生在订单写入后时，依然触发相同的事务完成回调。
     */
    @Test
    public void runtimeFailureAfterOrderWriteRollsBackAndCompensates() throws Exception {
        assertFailureRollsBack(new IllegalStateException("injected sales failure"));
    }

    /**
     * 早期校验失败发生在 Redis 预扣前时，仍写入 status=3，但不会执行 Redis 回补。
     */
    @Test
    public void earlyValidationFailureMarksRollbackWithoutRedisCompensation() throws Exception {
        List<String> events = new ArrayList<>();
        OrderServiceImpl target = new OrderServiceImpl();
        setField(target, "itemService", stub(ItemService.class, (proxy, method, args) -> {
            if (method.getName().equals("getItemByIdInCache")) {
                return null;
            }
            if (method.getName().equals("increaseStock")) {
                throw new AssertionError("Redis compensation must not run before pre-debit");
            }
            throw new AssertionError("Unexpected item call: " + method.getName());
        }));
        setField(target, "stockLogService", stub(StockLogService.class, (proxy, method, args) -> {
            if (method.getName().equals("markRollbackIfPending")) {
                events.add("markRollback");
                return true;
            }
            if (method.getName().equals("getById")) {
                return null;
            }
            throw new AssertionError("Unexpected stock log call: " + method.getName());
        }));

        AbstractPlatformTransactionManager manager = new AbstractPlatformTransactionManager() {
            @Override
            protected Object doGetTransaction() {
                return new Object();
            }

            @Override
            protected void doBegin(Object transaction, TransactionDefinition definition) {
                events.add("begin");
            }

            @Override
            protected void doCommit(DefaultTransactionStatus status) {
                events.add("commit");
            }

            @Override
            protected void doRollback(DefaultTransactionStatus status) {
                events.add("rollback");
            }
        };
        ProxyFactory factory = new ProxyFactory(target);
        factory.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        OrderService service = (OrderService) factory.getProxy();

        try {
            service.createOrder(23, 7, null, 1, "early-stock-log");
            fail("Expected validation failure");
        } catch (BusinessException expected) {
            // 校验失败仍由 rollbackFor=Exception.class 进入完成回调。
        }
        assertEquals(Arrays.asList("begin", "rollback", "markRollback"), events);
    }

    /**
     * 换 requestId 撞上活动资格唯一键时，事务先回滚并记录失败码，不能碰 Redis 库存。
     */
    @Test
    public void duplicatePromoPurchaseFailsBeforeRedisDebit() throws Exception {
        List<String> events = new ArrayList<>();
        ItemModel item = new ItemModel();
        item.setId(7);
        PromoModel promo = new PromoModel();
        promo.setId(1);
        promo.setStatus(2);
        promo.setStartDate(DateTime.now().minusHours(1));
        promo.setEndDate(DateTime.now().plusHours(1));
        item.setPromoModel(promo);
        UserModel user = new UserModel();
        user.setId(23);

        OrderServiceImpl target = new OrderServiceImpl();
        setField(target, "itemService", stub(ItemService.class, (proxy, method, args) -> {
            if ("getItemByIdInCache".equals(method.getName())) {
                return item;
            }
            throw new AssertionError("资格冲突后不能预扣或回补 Redis: " + method.getName());
        }));
        setField(target, "userService", stub(UserService.class, (proxy, method, args) -> user));
        setField(target, "promoPurchaseMapper", stub(PromoPurchaseMapper.class, (proxy, method, args) -> {
            events.add("claim");
            throw new DuplicateKeyException("duplicate promo purchase");
        }));
        setField(target, "stockLogService", stub(StockLogService.class, (proxy, method, args) -> {
            if ("markRollbackIfPending".equals(method.getName())) {
                assertEquals(Integer.valueOf(30005), args[1]);
                events.add("markRollback");
                return true;
            }
            throw new AssertionError("Unexpected stock log call: " + method.getName());
        }));
        AbstractPlatformTransactionManager manager = new AbstractPlatformTransactionManager() {
            @Override protected Object doGetTransaction() { return new Object(); }
            @Override protected void doBegin(Object transaction, TransactionDefinition definition) { events.add("begin"); }
            @Override protected void doCommit(DefaultTransactionStatus status) { events.add("commit"); }
            @Override protected void doRollback(DefaultTransactionStatus status) { events.add("rollback"); }
        };
        ProxyFactory factory = new ProxyFactory(target);
        factory.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        OrderService service = (OrderService) factory.getProxy();

        try {
            service.createOrder(23, 7, 1, 1, "duplicate-stock-log");
            fail("Expected duplicate purchase failure");
        } catch (BusinessException expected) {
            assertEquals(EmBusinessError.PROMO_ALREADY_PURCHASED.getErrCode(), expected.getErrCode());
        }
        assertEquals(Arrays.asList("begin", "claim", "rollback", "markRollback"), events);
    }

    /**
     * 构造订单写入后的故障，验证原始事务回滚、流水失败标记和 Redis 回补顺序。
     *
     * @param failure 注入的 checked exception 或 runtime exception
     */
    private void assertFailureRollsBack(Exception failure) throws Exception {
        List<String> events = new ArrayList<>();
        ItemModel item = new ItemModel();
        item.setId(7);
        item.setPrice(BigDecimal.TEN);
        UserModel user = new UserModel();
        user.setId(23);
        SequenceDO sequence = new SequenceDO();
        sequence.setName("order_info");
        sequence.setCurrentValue(1);
        sequence.setStep(1);

        OrderServiceImpl target = new OrderServiceImpl();
        setField(target, "itemService", stub(ItemService.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "getItemByIdInCache":
                    return item;
                case "decreaseStock":
                    return true;
                case "increaseSales":
                    throw failure;
                case "increaseStock":
                    events.add("restore");
                    return true;
                default:
                    throw new AssertionError("Unexpected item call: " + method.getName());
            }
        }));
        setField(target, "userService", stub(UserService.class, (proxy, method, args) -> {
            if (method.getName().equals("getUserByIdInCache")) {
                return user;
            }
            throw new AssertionError("Unexpected user call: " + method.getName());
        }));
        setField(target, "stockLogService", stub(StockLogService.class, (proxy, method, args) -> {
            if (method.getName().equals("markRollbackIfPending")) {
                events.add("markRollback");
                return true;
            }
            if (method.getName().equals("getById")) {
                return null;
            }
            throw new AssertionError("Unexpected stock log call: " + method.getName());
        }));
        setField(target, "sequenceDOMapper", stub(SequenceDOMapper.class, (proxy, method, args) -> {
            if (method.getName().equals("getSequenceByName")) {
                return sequence;
            }
            if (method.getName().equals("updateByPrimaryKeySelective")) {
                return 1;
            }
            throw new AssertionError("Unexpected sequence call: " + method.getName());
        }));
        setField(target, "orderDOMapper", stub(OrderDOMapper.class, (proxy, method, args) -> {
            if (method.getName().equals("insertSelective")) {
                events.add("insert");
                return 1;
            }
            throw new AssertionError("Unexpected order call: " + method.getName());
        }));

        // Use real Spring advice; record transaction decisions without external services.
        AbstractPlatformTransactionManager manager = new AbstractPlatformTransactionManager() {
            @Override
            protected Object doGetTransaction() {
                return new Object();
            }

            @Override
            protected void doBegin(Object transaction, TransactionDefinition definition) {
                events.add("begin");
            }

            @Override
            protected void doCommit(DefaultTransactionStatus status) {
                events.add("commit");
            }

            @Override
            protected void doRollback(DefaultTransactionStatus status) {
                events.add("rollback");
            }
        };
        ProxyFactory factory = new ProxyFactory(target);
        factory.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        OrderService service = (OrderService) factory.getProxy();

        try {
            service.createOrder(23, 7, null, 1, "test-stock-log");
            fail("Expected the injected failure");
        } catch (Exception actual) {
            assertSame(failure, actual);
        }
        assertEquals(Arrays.asList("begin", "insert", "rollback", "markRollback", "restore"), events);
    }

    /**
     * 用 JDK 动态代理构造只实现测试所需方法的依赖替身。
     */
    private static <T> T stub(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    /**
     * 注入 OrderServiceImpl 的测试依赖，保留真实 Spring 事务拦截器。
     */
    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = OrderServiceImpl.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
