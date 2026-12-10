package com.imooc.miaoshaproject.controller;

import com.google.common.util.concurrent.RateLimiter;
import com.imooc.miaoshaproject.dataobject.StockLogDO;
import com.imooc.miaoshaproject.error.BusinessException;
import com.imooc.miaoshaproject.error.EmBusinessError;
import com.imooc.miaoshaproject.mq.MqProducer;
import com.imooc.miaoshaproject.response.CommonReturnType;
import com.imooc.miaoshaproject.service.StockLogService;
import com.imooc.miaoshaproject.service.impl.OrderRateLimiter;
import com.imooc.miaoshaproject.service.model.OrderTransactionResult;
import com.imooc.miaoshaproject.service.model.UserModel;
import org.junit.Test;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import javax.servlet.http.HttpServletRequest;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * 离线验证 OrderController 的请求幂等、参数篡改拦截、队列限时背压和查单接口行为。
 *
 * 测试不连接外部 MySQL、Redis 或 RocketMQ，而是通过内存替身模拟登录态、售罄标记、
 * 流水服务与事务消息发送，验证入口在重试、并发冲突、慢下游超时和队列满时的可观测结果。
 */
public class OrderControllerIdempotencyTest {

    /**
     * 开关关闭和登录失败都跳过共享桶。放行后仍复用已完成的订单。
     */
    @Test
    public void sharedLimitRunsAfterLoginAndKeepsOriginalOrder() throws Exception {
        AtomicInteger scriptCalls = new AtomicInteger();
        StockLogDO existing = stockLog("log-limit", 9, "req-limit", 1, 6, 1, 2, "ORDER-LIMIT");
        OrderRateLimiter limiter = fakeLimiter(() -> {
            scriptCalls.incrementAndGet();
            return 1L;
        });
        OrderController anonymous = buildController(
                null, false, null, null, newDirectExecutor(), 500L);
        setField(anonymous, "globalRateLimitEnabled", true);
        setField(anonymous, "orderRateLimiter", limiter);
        assertCreateRejected(anonymous, EmBusinessError.USER_NOT_LOGIN);

        OrderController loggedIn = buildController(loginUser(9), true,
                stockLogServiceWithExisting(existing), null, newDirectExecutor(), 500L);
        setField(loggedIn, "orderRateLimiter", limiter);
        assertEquals("success", loggedIn.createOrder(6, 1, 1, null, "req-limit").getStatus());
        assertEquals(0, scriptCalls.get());

        setField(loggedIn, "globalRateLimitEnabled", true);
        // 使用新桶隔离本机限流状态，确保第二次请求能验证全局桶。
        setField(loggedIn, "orderCreateRateLimiter", RateLimiter.create(1000.0));
        OrderTransactionResult result =
                (OrderTransactionResult) loggedIn.createOrder(6, 1, 1, null, "req-limit").getData();
        assertEquals("ORDER-LIMIT", result.getOrderId());
        assertEquals(1, scriptCalls.get());
        assertEquals("success", loggedIn.queryOrderResult("req-limit").getStatus());
        assertEquals(1, scriptCalls.get());
    }

    /**
     * 耗尽、超时及未知结果都在查询流水之前结束，也不会提交任务或投递 MQ。
     */
    @Test
    public void refusedSharedPermitNeverReachesOrderWork() throws Exception {
        StockLogService unexpectedLookup = stub(StockLogService.class, (proxy, method, args) -> {
            throw new AssertionError("限流拒绝后访问了订单流水");
        });
        OrderController controller = buildController(
                loginUser(9), false, unexpectedLookup, null, null, 500L);
        setField(controller, "globalRateLimitEnabled", true);
        setField(controller, "orderRateLimiter", fakeLimiter(() -> 0L));
        assertCreateRejected(controller, EmBusinessError.RATELIMIT);

        AtomicInteger scriptCalls = new AtomicInteger();
        setField(controller, "orderRateLimiter", fakeLimiter(() -> {
            scriptCalls.incrementAndGet();
            throw new QueryTimeoutException("测试注入的脚本执行超时");
        }));
        setField(controller, "orderCreateRateLimiter", RateLimiter.create(1000.0));
        assertCreateRejected(controller, EmBusinessError.QUEUE_BUSY);
        assertEquals(1, scriptCalls.get());

        setField(controller, "orderRateLimiter", fakeLimiter(() -> null));
        setField(controller, "orderCreateRateLimiter", RateLimiter.create(1000.0));
        assertCreateRejected(controller, EmBusinessError.QUEUE_BUSY);
    }

    private static OrderRateLimiter fakeLimiter(java.util.function.Supplier<Long> decision) {
        StringRedisTemplate redis = new StringRedisTemplate() {
            @Override
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                return script.getResultType().cast(decision.get());
            }
        };
        return new OrderRateLimiter(redis, true, 6, 2);
    }

    private static void assertCreateRejected(OrderController controller, EmBusinessError error) throws Exception {
        try {
            controller.createOrder(6, 1, 1, null, "req-limit");
            fail("预期下单失败");
        } catch (BusinessException exception) {
            assertEquals(error.getErrCode(), exception.getErrCode());
        }
    }

    /**
     * 原单成功后即使商品已置售罄标记，同 requestId 重试仍绕过售罄与 MQ 直接返回原 orderId。
     */
    @Test
    public void retryAfterSoldOutReturnsOriginalOrderWithoutSendingMq() throws Exception {
        StockLogDO committed = stockLog("log-1", 9, "req-001", 1, 6, 1, 2, "ORDER-001");
        AtomicInteger mqCalls = new AtomicInteger(0);
        OrderController controller = buildController(
                loginUser(9),
                true,
                stockLogServiceWithExisting(committed),
                mqProducerCounting(mqCalls, null),
                newDirectExecutor(),
                500L);

        CommonReturnType response = controller.createOrder(6, 1, 1, "expired-token", "req-001");

        assertEquals("success", response.getStatus());
        OrderTransactionResult result = (OrderTransactionResult) response.getData();
        assertEquals("req-001", result.getRequestId());
        assertEquals("log-1", result.getStockLogId());
        assertEquals("ORDER-001", result.getOrderId());
        assertEquals(0, mqCalls.get());
    }

    /**
     * 重复购买的失败码来自原流水；同号重试和查单都返回相同的已购买错误。
     */
    @Test
    public void duplicatePurchaseRetryAndQueryReturnPersistedError() throws Exception {
        StockLogDO rolledBack = stockLog("log-duplicate", 9, "req-duplicate", 1, 6, 1, 3, null);
        rolledBack.setFailCode(EmBusinessError.PROMO_ALREADY_PURCHASED.getErrCode());
        AtomicInteger mqCalls = new AtomicInteger();
        OrderController controller = buildController(loginUser(9), false,
                stockLogServiceWithExisting(rolledBack), mqProducerCounting(mqCalls, null),
                newDirectExecutor(), 500L);

        try {
            controller.createOrder(6, 1, 1, null, "req-duplicate");
            fail("Expected persisted duplicate purchase failure");
        } catch (BusinessException expected) {
            assertEquals(EmBusinessError.PROMO_ALREADY_PURCHASED.getErrCode(), expected.getErrCode());
        }
        try {
            controller.queryOrderResult("req-duplicate");
            fail("Expected the same failure from order result query");
        } catch (BusinessException expected) {
            assertEquals(EmBusinessError.PROMO_ALREADY_PURCHASED.getErrCode(), expected.getErrCode());
        }
        assertEquals(0, mqCalls.get());
    }

    /** 首次请求收到事务 MQ 明确回滚时，应立即呈现持久化的已购买失败码。 */
    @Test
    public void firstDuplicatePurchaseResponseUsesFailureCode() throws Exception {
        StockLogDO pending = stockLog("log-new-duplicate", 9, "req-new-duplicate", 1, 6, 1, 1, null);
        StockLogService service = stub(StockLogService.class, (proxy, method, args) -> {
            if ("getByUserAndRequestId".equals(method.getName())) {
                return null;
            }
            if ("createOrFind".equals(method.getName())) {
                return StockLogService.CreateResult.created(pending);
            }
            throw new AssertionError("Unexpected stock log call: " + method.getName());
        });
        MqProducer producer = new MqProducer() {
            @Override
            public OrderTransactionResult transactionAsyncReduceStock(Integer userId, Integer itemId,
                                                                      Integer promoId, Integer amount,
                                                                      String stockLogId, String requestId) {
                return OrderTransactionResult.failed(requestId, stockLogId,
                        EmBusinessError.PROMO_ALREADY_PURCHASED.getErrCode());
            }
        };
        OrderController controller = buildController(loginUser(9), false, service, producer,
                newDirectExecutor(), 500L);
        try {
            controller.createOrder(6, 1, 1, null, "req-new-duplicate");
            fail("Expected duplicate purchase failure");
        } catch (BusinessException expected) {
            assertEquals(EmBusinessError.PROMO_ALREADY_PURCHASED.getErrCode(), expected.getErrCode());
        }
    }

    /**
     * 同一个 requestId 若被修改商品或数量参数，入口直接拒绝，防止错单。
     */
    @Test
    public void retryWithTamperedParametersIsRejected() throws Exception {
        StockLogDO committed = stockLog("log-2", 9, "req-002", 1, 6, 1, 2, "ORDER-002");
        OrderController controller = buildController(
                loginUser(9),
                false,
                stockLogServiceWithExisting(committed),
                mqProducerCounting(new AtomicInteger(0), null),
                newDirectExecutor(),
                500L);

        try {
            controller.createOrder(6, 2, 1, "token-1", "req-002");
            fail("Expected parameter validation error when amount is tampered");
        } catch (BusinessException ex) {
            assertEquals(EmBusinessError.PARAMETER_VALIDATION_ERROR.getErrCode(), ex.getErrCode());
        }
    }

    /**
     * 并发穿透预查并在工作线程命中唯一键冲突时，直接复用已有流水结果，不重复发送半消息。
     */
    @Test
    public void concurrentConflictInWorkerDoesNotSendDuplicateMq() throws Exception {
        StockLogDO existing = stockLog("log-3", 9, "req-003", 0, 7, 1, 1, null);
        AtomicInteger mqCalls = new AtomicInteger(0);
        StockLogService service = stub(StockLogService.class, (proxy, method, args) -> {
            if ("getByUserAndRequestId".equals(method.getName())) {
                // 模拟入口预查尚未看到记录，进入工作线程后撞上唯一索引。
                return null;
            }
            if ("createOrFind".equals(method.getName())) {
                return StockLogService.CreateResult.existing(existing);
            }
            throw new AssertionError("Unexpected call: " + method.getName());
        });
        OrderController controller = buildController(
                loginUser(9),
                false,
                service,
                mqProducerCounting(mqCalls, null),
                newDirectExecutor(),
                500L);

        CommonReturnType response = controller.createOrder(7, 1, null, null, "req-003");

        assertEquals("pending", response.getStatus());
        OrderTransactionResult result = (OrderTransactionResult) response.getData();
        assertEquals("req-003", result.getRequestId());
        assertEquals("log-3", result.getStockLogId());
        assertEquals(0, mqCalls.get());
    }

    /**
     * 工作线程处理慢于 queueWaitTimeoutMs 时，HTTP 线程限时返回 pending 且不中断后台任务。
     */
    @Test
    public void queueWaitTimeoutReturnsPendingWithoutCancellingWorker() throws Exception {
        CountDownLatch workerFinished = new CountDownLatch(1);
        AtomicBoolean workerInterrupted = new AtomicBoolean(false);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            StockLogService service = stub(StockLogService.class, (proxy, method, args) -> {
                if ("getByUserAndRequestId".equals(method.getName())) {
                    return null;
                }
                if ("createOrFind".equals(method.getName())) {
                    return StockLogService.CreateResult.created(
                            stockLog("log-slow", 9, "req-slow", 0, 7, 1, 1, null));
                }
                throw new AssertionError("Unexpected call: " + method.getName());
            });
            MqProducer slowProducer = new MqProducer() {
                @Override
                public OrderTransactionResult transactionAsyncReduceStock(Integer userId, Integer itemId,
                                                                          Integer promoId, Integer amount,
                                                                          String stockLogId, String requestId) {
                    try {
                        Thread.sleep(150L);
                    } catch (InterruptedException e) {
                        workerInterrupted.set(true);
                        Thread.currentThread().interrupt();
                    } finally {
                        workerFinished.countDown();
                    }
                    return OrderTransactionResult.success(requestId, stockLogId, "ORDER-SLOW");
                }
            };

            OrderController controller = buildController(
                    loginUser(9), false, service, slowProducer, pool, 30L);

            CommonReturnType response = controller.createOrder(7, 1, null, null, "req-slow");

            assertEquals("pending", response.getStatus());
            OrderTransactionResult result = (OrderTransactionResult) response.getData();
            assertEquals("req-slow", result.getRequestId());
            // 后台任务应继续自然完成，不能被超时分支 cancel(true) 打断。
            assertTrue("Worker should finish naturally after HTTP timeout",
                    workerFinished.await(2, TimeUnit.SECONDS));
            assertFalse("Worker must not be interrupted on HTTP wait timeout", workerInterrupted.get());
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * 线程池拒绝任务时返回独立的 QUEUE_BUSY 错误码，与本地限流 RATELIMIT 区分。
     */
    @Test
    public void rejectedQueueReturnsQueueBusyError() throws Exception {
        ExecutorService rejectingExecutor = new AbstractExecutorService() {
            @Override
            public void shutdown() {
            }

            @Override
            public java.util.List<Runnable> shutdownNow() {
                return Collections.emptyList();
            }

            @Override
            public boolean isShutdown() {
                return false;
            }

            @Override
            public boolean isTerminated() {
                return false;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return true;
            }

            @Override
            public void execute(Runnable command) {
                throw new RejectedExecutionException("queue full");
            }
        };

        OrderController controller = buildController(
                loginUser(9),
                false,
                stockLogServiceWithExisting(null),
                mqProducerCounting(new AtomicInteger(0), null),
                rejectingExecutor,
                500L);

        try {
            controller.createOrder(7, 1, null, null, "req-full");
            fail("Expected QUEUE_BUSY when thread pool rejects task");
        } catch (BusinessException ex) {
            assertEquals(EmBusinessError.QUEUE_BUSY.getErrCode(), ex.getErrCode());
        }
    }

    /**
     * 查单接口 GET /order/result 准确映射未落库、status=1、status=2、status=3 四种状态。
     */
    @Test
    public void queryOrderResultMapsAllStates() throws Exception {
        final StockLogDO[] holder = new StockLogDO[1];
        StockLogService service = stub(StockLogService.class, (proxy, method, args) -> {
            if ("getByUserAndRequestId".equals(method.getName())) {
                return holder[0];
            }
            throw new AssertionError("Unexpected call: " + method.getName());
        });
        OrderController controller = buildController(
                loginUser(9),
                false,
                service,
                mqProducerCounting(new AtomicInteger(0), null),
                newDirectExecutor(),
                500L);

        // 1. 尚未落库（仍在队列中）→ pending
        holder[0] = null;
        CommonReturnType notFound = controller.queryOrderResult("req-q1");
        assertEquals("pending", notFound.getStatus());
        assertEquals("req-q1", ((OrderTransactionResult) notFound.getData()).getRequestId());

        // 2. status=1（待确认）→ pending
        holder[0] = stockLog("log-q1", 9, "req-q1", 1, 6, 1, 1, null);
        CommonReturnType pending = controller.queryOrderResult("req-q1");
        assertEquals("pending", pending.getStatus());
        assertEquals("log-q1", ((OrderTransactionResult) pending.getData()).getStockLogId());

        // 3. status=2（已提交）→ success + orderId
        holder[0] = stockLog("log-q1", 9, "req-q1", 1, 6, 1, 2, "ORDER-Q1");
        CommonReturnType committed = controller.queryOrderResult("req-q1");
        assertEquals("success", committed.getStatus());
        assertEquals("ORDER-Q1", ((OrderTransactionResult) committed.getData()).getOrderId());

        // 4. status=3（已回滚）→ 抛出明确失败异常
        holder[0] = stockLog("log-q1", 9, "req-q1", 1, 6, 1, 3, null);
        try {
            controller.queryOrderResult("req-q1");
            fail("Expected failure for rolled-back stock log");
        } catch (BusinessException ex) {
            assertEquals(EmBusinessError.UNKNOWN_ERROR.getErrCode(), ex.getErrCode());
        }
    }

    /**
     * 构造注入了内存替身的 OrderController，避免启动 Spring 容器和外部中间件。
     */
    private static OrderController buildController(UserModel loginUser,
                                                   boolean soldOut,
                                                   StockLogService stockLogService,
                                                   MqProducer mqProducer,
                                                   ExecutorService executorService,
                                                   long timeoutMs) throws Exception {
        OrderController controller = new OrderController();
        HttpServletRequest request = stub(HttpServletRequest.class, (proxy, method, args) -> {
            if ("getParameterMap".equals(method.getName())) {
                return Collections.singletonMap("token", new String[]{"login-token"});
            }
            if ("getParameter".equals(method.getName())) {
                return "login-token";
            }
            return null;
        });

        @SuppressWarnings("unchecked")
        ValueOperations<Object, Object> valueOps = stub(ValueOperations.class, (proxy, method, args) -> {
            if ("get".equals(method.getName())) {
                if ("login-token".equals(args[0])) {
                    return loginUser;
                }
                return "promo-token-ok";
            }
            return null;
        });

        RedisTemplate<Object, Object> redisTemplate = new RedisTemplate<Object, Object>() {
            @Override
            public ValueOperations<Object, Object> opsForValue() {
                return valueOps;
            }

            @Override
            public Boolean hasKey(Object key) {
                return soldOut;
            }
        };

        setField(controller, "httpServletRequest", request);
        setField(controller, "redisTemplate", redisTemplate);
        setField(controller, "stockLogService", stockLogService);
        setField(controller, "mqProducer", mqProducer);
        setField(controller, "executorService", executorService);
        setField(controller, "orderCreateRateLimiter", RateLimiter.create(1000.0));
        setField(controller, "soldOutFlag", true);
        setField(controller, "secondKillGate", false);
        setField(controller, "queueDischarge", true);
        setField(controller, "queueWaitTimeoutMs", timeoutMs);
        return controller;
    }

    private static StockLogService stockLogServiceWithExisting(final StockLogDO existing) {
        return stub(StockLogService.class, (proxy, method, args) -> {
            if ("getByUserAndRequestId".equals(method.getName())) {
                return existing;
            }
            throw new AssertionError("Unexpected stockLogService call: " + method.getName());
        });
    }

    private static MqProducer mqProducerCounting(final AtomicInteger counter, final String orderId) {
        return new MqProducer() {
            @Override
            public OrderTransactionResult transactionAsyncReduceStock(Integer userId, Integer itemId,
                                                                      Integer promoId, Integer amount,
                                                                      String stockLogId, String requestId) {
                counter.incrementAndGet();
                return OrderTransactionResult.success(requestId, stockLogId, orderId);
            }
        };
    }

    private static ExecutorService newDirectExecutor() {
        return new AbstractExecutorService() {
            @Override
            public void shutdown() {
            }

            @Override
            public java.util.List<Runnable> shutdownNow() {
                return Collections.emptyList();
            }

            @Override
            public boolean isShutdown() {
                return false;
            }

            @Override
            public boolean isTerminated() {
                return false;
            }

            @Override
            public boolean awaitTermination(long timeout, TimeUnit unit) {
                return true;
            }

            @Override
            public void execute(Runnable command) {
                command.run();
            }
        };
    }

    private static UserModel loginUser(int userId) {
        UserModel user = new UserModel();
        user.setId(userId);
        return user;
    }

    private static StockLogDO stockLog(String stockLogId, int userId, String requestId, int promoId,
                                       int itemId, int amount, int status, String orderId) {
        StockLogDO log = new StockLogDO();
        log.setStockLogId(stockLogId);
        log.setUserId(userId);
        log.setRequestId(requestId);
        log.setPromoId(promoId);
        log.setItemId(itemId);
        log.setAmount(amount);
        log.setStatus(status);
        log.setOrderId(orderId);
        return log;
    }

    private static <T> T stub(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = OrderController.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
