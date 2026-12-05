package com.imooc.miaoshaproject.mq;

import com.alibaba.druid.pool.DruidDataSource;
import com.imooc.miaoshaproject.dao.ItemDOMapper;
import com.imooc.miaoshaproject.dao.OrderDOMapper;
import com.imooc.miaoshaproject.dao.SequenceDOMapper;
import com.imooc.miaoshaproject.dao.StockLogDOMapper;
import com.imooc.miaoshaproject.dataobject.StockLogDO;
import com.imooc.miaoshaproject.error.BusinessException;
import com.imooc.miaoshaproject.error.EmBusinessError;
import com.imooc.miaoshaproject.service.ItemService;
import com.imooc.miaoshaproject.service.OrderService;
import com.imooc.miaoshaproject.service.UserService;
import com.imooc.miaoshaproject.service.impl.OrderServiceImpl;
import com.imooc.miaoshaproject.service.impl.StockLogService;
import com.imooc.miaoshaproject.service.impl.StockReservation;
import com.imooc.miaoshaproject.service.model.ItemModel;
import com.imooc.miaoshaproject.service.model.OrderModel;
import com.imooc.miaoshaproject.service.model.OrderTransactionOutcome;
import com.imooc.miaoshaproject.service.model.UserModel;
import org.apache.rocketmq.client.producer.LocalTransactionState;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.lang.reflect.InvocationTargetException;
import java.net.URI;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** Tests claim arbitration and post-rollback JDBC cleanup on a two-connection MySQL pool. */
public class OrderRecoveryMySqlIT {
    private final int userId = 2147000000;
    private final List<String> fixtures = new ArrayList<>();
    private final ThreadLocal<Boolean> cleaned = new ThreadLocal<>();
    private final StockReservation legacyMode = new StockReservation(null, "redis", true);
    private DruidDataSource pool;
    private JdbcTemplate jdbc;
    private StockLogDOMapper logs;
    private SqlSessionTemplate session;
    private DataSourceTransactionManager manager;

    @Before
    public void connect() throws Exception {
        String url = System.getenv("MIAOSHA_STOCK_IT_JDBC_URL");
        assertNotNull("Configure the dedicated MySQL test URL", url);
        assertTrue(url.startsWith("jdbc:mysql://"));
        URI address = new URI(url.substring("jdbc:".length()));
        assertTrue("Must use the dedicated local fixture", "127.0.0.1".equals(address.getHost())
                && "/miaosha_stock_consume_it".equals(address.getPath()));
        pool = new DruidDataSource();
        pool.setUrl(url);
        pool.setUsername(System.getenv("MIAOSHA_STOCK_IT_USERNAME"));
        pool.setPassword(System.getenv("MIAOSHA_STOCK_IT_PASSWORD"));
        pool.setDriverClassName("com.mysql.jdbc.Driver");
        pool.setMaxActive(2);
        pool.setMaxWait(2500);
        jdbc = new JdbcTemplate(pool);
        assertEquals("miaosha_stock_consume_it", jdbc.queryForObject("SELECT DATABASE()", String.class));
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(pool);
        factory.setMapperLocations(new Resource[]{new ClassPathResource("mapping/StockLogDOMapper.xml"),
                new ClassPathResource("mapping/ItemDOMapper.xml"), new ClassPathResource("mapping/OrderDOMapper.xml"),
                new ClassPathResource("mapping/SequenceDOMapper.xml")});
        session = new SqlSessionTemplate(factory.getObject());
        logs = session.getMapper(StockLogDOMapper.class);
        manager = new DataSourceTransactionManager(pool) {
            @Override
            protected void doCleanupAfterCompletion(Object transaction) {
                super.doCleanupAfterCompletion(transaction);
                cleaned.set(true);
            }
        };
    }

    @After
    public void removeFixtures() {
        try {
            for (String stockLogId : fixtures) {
                jdbc.update("DELETE FROM stock_log WHERE stock_log_id = ?", stockLogId);
            }
        } finally {
            if (pool != null) pool.close();
        }
    }

    @Test
    public void bothFullPoolTransactionsReturnTheirConnectionBeforeWritingFailure() throws Exception {
        StockLogService claims = transactional(new StockLogService(logs, legacyMode), StockLogService.class);
        StockLogDO first = request(UUID.randomUUID().toString());
        StockLogDO second = request(UUID.randomUUID().toString());
        claims.claim(first);
        claims.claim(second);
        CountDownLatch occupied = new CountDownLatch(2);
        AtomicInteger failuresWritten = new AtomicInteger();
        AtomicInteger entered = new AtomicInteger();
        OrderServiceImpl order = new OrderServiceImpl();
        MqProducerTest.set(order, "itemService", MqProducerTest.stub(ItemService.class, (proxy, method, args) -> {
            assertEquals("getItemByIdInCache", method.getName());
            assertTrue(TransactionSynchronizationManager.hasResource(pool));
            assertEquals(Integer.valueOf(1), jdbc.queryForObject("SELECT 1", Integer.class));
            int call = entered.incrementAndGet();
            if (call == 2) assertEquals(2, pool.getActiveCount());
            occupied.countDown();
            assertTrue("Both transactions must reach the fault before either leaves", occupied.await(4, TimeUnit.SECONDS));
            if (call == 1) throw new BusinessException(EmBusinessError.USER_NOT_EXIST);
            throw new IllegalStateException("injected early runtime failure");
        }));
        StockLogDOMapper observingMapper = MqProducerTest.stub(StockLogDOMapper.class, (proxy, method, args) -> {
            if (method.getName().equals("closePending")) {
                assertTrue(Boolean.TRUE.equals(cleaned.get()));
                assertFalse(TransactionSynchronizationManager.hasResource(pool));
                failuresWritten.incrementAndGet();
            }
            try {
                return method.invoke(logs, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        });
        MqProducer producer = MqProducerTest.producer(observingMapper);
        MqProducerTest.set(producer, "orderService", transactional(order, OrderService.class));
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<LocalTransactionState> a = workers.submit(() -> producer.executeLocalOrder(userId, 6, null, 1, first.getStockLogId()));
            Future<LocalTransactionState> b = workers.submit(() -> producer.executeLocalOrder(userId, 6, null, 1, second.getStockLogId()));
            assertEquals(LocalTransactionState.ROLLBACK_MESSAGE, a.get(8, TimeUnit.SECONDS));
            assertEquals(LocalTransactionState.ROLLBACK_MESSAGE, b.get(8, TimeUnit.SECONDS));
            assertEquals(2, failuresWritten.get());
            assertEquals(Integer.valueOf(3), logs.selectByPrimaryKey(first.getStockLogId()).getStatus());
            assertEquals(Integer.valueOf(3), logs.selectByPrimaryKey(second.getStockLogId()).getStatus());
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(8, TimeUnit.SECONDS));
        }
    }

    @Test
    public void concurrentClaimsCommitOnlyOneRequestRow() throws Exception {
        StockLogService service = transactional(new StockLogService(logs, legacyMode), StockLogService.class);
        String id = UUID.randomUUID().toString();
        StockLogDO first = request(id);
        StockLogDO second = request(id);
        CountDownLatch ready = new CountDownLatch(2);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> a = workers.submit(() -> tryClaim(service, first, ready));
            Future<Boolean> b = workers.submit(() -> tryClaim(service, second, ready));
            boolean wonA = a.get(8, TimeUnit.SECONDS);
            assertTrue(wonA != b.get(8, TimeUnit.SECONDS));
            StockLogDO winner = logs.selectByRequest(userId, id);
            assertEquals(wonA ? first.getStockLogId() : second.getStockLogId(), winner.getStockLogId());
            assertNotNull(winner.getCreatedAt());
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(8, TimeUnit.SECONDS));
        }
    }

    @Test
    public void bothFaultTypesRollBackOrderSalesAndSuccessfulStockLogTogether() throws Exception {
        StockLogService claims = transactional(new StockLogService(logs, legacyMode), StockLogService.class);
        ItemModel item = new ItemModel();
        item.setId(6);
        item.setPrice(BigDecimal.TEN);
        UserModel user = new UserModel();
        user.setId(userId);
        AtomicInteger available = new AtomicInteger(10);
        ItemDOMapper itemMapper = session.getMapper(ItemDOMapper.class);
        ItemService stock = MqProducerTest.stub(ItemService.class, (proxy, method, args) -> {
            switch (method.getName()) {
                case "getItemByIdInCache": return item;
                case "decreaseStock": return available.decrementAndGet() >= 0;
                case "increaseSales": assertEquals(1, itemMapper.increaseSales(6, 1)); return null;
                case "increaseStock": available.incrementAndGet(); return true;
                default: throw new AssertionError(method.getName());
            }
        });
        int sales = jdbc.queryForObject("SELECT sales FROM item WHERE id=6", Integer.class);
        int previousOrders = jdbc.queryForObject("SELECT COUNT(*) FROM order_info WHERE user_id=?", Integer.class, userId);
        for (boolean checked : new boolean[]{true, false}) {
            StockLogDO request = request(UUID.randomUUID().toString());
            claims.claim(request);
            class FailingOrder extends OrderServiceImpl {
                @Override
                @Transactional(rollbackFor = Exception.class)
                public OrderModel createOrder(Integer uid, Integer iid, Integer promo, Integer amount,
                                              String id, OrderTransactionOutcome outcome) throws BusinessException {
                    OrderModel order = super.createOrder(uid, iid, promo, amount, id, outcome);
                    assertNotNull(session.getMapper(OrderDOMapper.class).selectByPrimaryKey(order.getId()));
                    assertEquals(Integer.valueOf(2), logs.selectByPrimaryKey(id).getStatus());
                    assertEquals(Integer.valueOf(sales + 1), jdbc.queryForObject("SELECT sales FROM item WHERE id=6", Integer.class));
                    if (checked) throw new BusinessException(EmBusinessError.UNKNOWN_ERROR);
                    throw new IllegalStateException("injected fault after all writes");
                }
            }
            FailingOrder order = new FailingOrder();
            setOrder(order, "userService", MqProducerTest.stub(UserService.class, (proxy, method, args) -> user));
            setOrder(order, "itemService", stock);
            setOrder(order, "orderDOMapper", session.getMapper(OrderDOMapper.class));
            setOrder(order, "stockLogDOMapper", logs);
            setOrder(order, "sequenceDOMapper", session.getMapper(SequenceDOMapper.class));
            setOrder(order, "reservations", legacyMode);
            setOrder(order, "mqAsyncSync", true);
            MqProducer producer = MqProducerTest.producer(logs);
            MqProducerTest.set(producer, "orderService", transactional(order, OrderService.class));
            MqProducerTest.set(producer, "itemService", stock);
            assertEquals(LocalTransactionState.ROLLBACK_MESSAGE, producer.executeLocalOrder(userId, 6, null, 1, request.getStockLogId()));
            assertEquals(Integer.valueOf(3), logs.selectByPrimaryKey(request.getStockLogId()).getStatus());
            assertEquals(Integer.valueOf(sales), jdbc.queryForObject("SELECT sales FROM item WHERE id=6", Integer.class));
            assertEquals(Integer.valueOf(previousOrders), jdbc.queryForObject("SELECT COUNT(*) FROM order_info WHERE user_id=?", Integer.class, userId));
            assertEquals(10, available.get());
        }
    }

    @Test
    public void closeCannotOverwriteWinningCommit() throws Exception {
        StockLogService claims = transactional(new StockLogService(logs, legacyMode), StockLogService.class);
        StockLogDO log = request(UUID.randomUUID().toString());
        claims.claim(log);
        Timestamp afterClaim = logs.databaseTime();
        CountDownLatch decisionWritten = new CountDownLatch(1);
        CountDownLatch closeStarted = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<?> write = workers.submit(() -> new org.springframework.transaction.support.TransactionTemplate(manager)
                    .execute(status -> {
                        assertEquals(1, logs.commitPending(log.getStockLogId(), "fixture-order"));
                        decisionWritten.countDown();
                        await(closeStarted);
                        return null;
                    }));
            Future<Integer> close = workers.submit(() -> {
                await(decisionWritten);
                closeStarted.countDown();
                return logs.closeExpired(log.getStockLogId(), afterClaim);
            });
            write.get(8, TimeUnit.SECONDS);
            assertEquals(Integer.valueOf(0), close.get(8, TimeUnit.SECONDS));
            assertEquals(Integer.valueOf(2), logs.selectByPrimaryKey(log.getStockLogId()).getStatus());
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(8, TimeUnit.SECONDS));
        }
    }

    private void setOrder(OrderServiceImpl target, String name, Object value) throws Exception {
        java.lang.reflect.Field field = OrderServiceImpl.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private void await(CountDownLatch point) {
        try {
            assertTrue(point.await(4, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private boolean tryClaim(StockLogService service, StockLogDO request, CountDownLatch ready) throws Exception {
        ready.countDown();
        assertTrue(ready.await(4, TimeUnit.SECONDS));
        try {
            service.claim(request);
            return true;
        } catch (DuplicateKeyException e) {
            return false;
        }
    }

    private StockLogDO request(String requestId) {
        StockLogDO log = new StockLogDO();
        log.setStockLogId(UUID.randomUUID().toString());
        log.setUserId(userId);
        log.setRequestId(requestId);
        log.setItemId(6);
        log.setAmount(1);
        fixtures.add(log.getStockLogId());
        return log;
    }

    private <T> T transactional(T target, Class<T> type) {
        ProxyFactory factory = new ProxyFactory(target);
        factory.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        return type.cast(factory.getProxy());
    }
}
