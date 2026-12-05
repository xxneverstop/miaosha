package com.imooc.miaoshaproject.controller;

import com.imooc.miaoshaproject.dao.StockLogDOMapper;
import com.imooc.miaoshaproject.dataobject.StockLogDO;
import com.imooc.miaoshaproject.mq.MqProducer;
import com.imooc.miaoshaproject.response.CommonReturnType;
import com.imooc.miaoshaproject.service.impl.StockLogService;
import org.apache.rocketmq.client.producer.LocalTransactionState;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** Exercises the waiter's interruption without cancelling the order accepted by the queue. */
public class OrderControllerTest {
    @Test
    public void anInterruptedWaitReturnsPendingAndLeavesTheAcceptedOrderRunnable() throws Exception {
        StockLogDO request = new StockLogDO();
        request.setStockLogId("owned-stock-log");
        request.setRequestId("f0740103-371c-49ef-8cdb-b2e03e8431ff");
        request.setUserId(7);
        request.setItemId(6);
        request.setAmount(1);
        request.setStatus(StockLogDO.PENDING);
        OrderController controller = new OrderController();
        StockLogDOMapper mapper = (StockLogDOMapper) Proxy.newProxyInstance(StockLogDOMapper.class.getClassLoader(),
                new Class<?>[]{StockLogDOMapper.class}, (proxy, method, args) -> {
                    assertEquals("selectByRequest", method.getName());
                    return request;
                });
        field(controller, "stockLogs", new StockLogService(mapper, null));
        field(controller, "mqProducer", new MqProducer() {
            @Override
            public LocalTransactionState transactionAsyncReduceStock(Integer userId, Integer itemId, Integer promoId,
                                                                      Integer amount, String stockLogId) {
                request.setStatus(StockLogDO.COMMITTED);
                request.setOrderId("confirmed-order");
                return LocalTransactionState.COMMIT_MESSAGE;
            }
        });
        AtomicReference<Runnable> accepted = new AtomicReference<>();
        field(controller, "queueDischarge", true);
        field(controller, "executorService", new AbstractExecutorService() {
            @Override public void execute(Runnable task) { accepted.set(task); }
            @Override public void shutdown() { }
            @Override public List<Runnable> shutdownNow() { return Collections.emptyList(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return false; }
            @Override public boolean awaitTermination(long time, TimeUnit unit) { return false; }
        });
        Method run = OrderController.class.getDeclaredMethod("runOrder", StockLogDO.class);
        run.setAccessible(true);
        try {
            Thread.currentThread().interrupt();
            CommonReturnType first = (CommonReturnType) run.invoke(controller, request);
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals("pending", first.getStatus());
            assertEquals(request.getRequestId(), ((Map<?, ?>) first.getData()).get("requestId"));
        } finally {
            Thread.interrupted();
        }
        assertNotNull(accepted.get());
        accepted.get().run();
        assertEquals(Integer.valueOf(StockLogDO.COMMITTED), request.getStatus());
        assertEquals("confirmed-order", request.getOrderId());
    }

    private void field(OrderController target, String name, Object value) throws Exception {
        Field field = OrderController.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
