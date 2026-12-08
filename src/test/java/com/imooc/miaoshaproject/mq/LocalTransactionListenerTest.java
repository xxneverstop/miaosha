package com.imooc.miaoshaproject.mq;

import com.imooc.miaoshaproject.dataobject.StockLogDO;
import com.imooc.miaoshaproject.error.BusinessException;
import com.imooc.miaoshaproject.error.EmBusinessError;
import com.imooc.miaoshaproject.service.OrderService;
import com.imooc.miaoshaproject.service.StockLogService;
import com.imooc.miaoshaproject.service.model.OrderModel;
import org.apache.rocketmq.client.producer.LocalTransactionState;
import org.apache.rocketmq.common.message.MessageExt;
import org.junit.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.Charset;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;

/**
 * 验证 RocketMQ 本地事务执行和 Broker 回查使用同一套库存流水状态映射。
 *
 * 测试通过动态代理替换订单服务和流水服务，分别构造 checked exception、runtime exception、
 * status=1、status=2、status=3 及未知状态，证明异常类型不会直接决定 MQ 事务结果。
 */
public class LocalTransactionListenerTest {

    /**
     * status=1、status=2、status=3 和未知状态分别映射到 UNKNOWN、COMMIT、ROLLBACK 和 UNKNOWN。
     */
    @Test
    public void resolveMapsPersistedStates() {
        final StockLogDO stockLog = new StockLogDO();
        StockLogService stockLogService = stockLogServiceReturning(stockLog);
        LocalTransactionListener listener = new LocalTransactionListener(orderServiceReturningSuccess(), stockLogService);

        stockLog.setStatus(1);
        assertEquals(LocalTransactionState.UNKNOW, listener.resolveLocalTransactionState("log-1"));
        stockLog.setStatus(2);
        assertEquals(LocalTransactionState.COMMIT_MESSAGE, listener.resolveLocalTransactionState("log-1"));
        stockLog.setStatus(3);
        assertEquals(LocalTransactionState.ROLLBACK_MESSAGE, listener.resolveLocalTransactionState("log-1"));
        stockLog.setStatus(99);
        assertEquals(LocalTransactionState.UNKNOW, listener.resolveLocalTransactionState("log-1"));
        stockLog.setStatus(null);
        assertEquals(LocalTransactionState.UNKNOW, listener.resolveLocalTransactionState("log-1"));
    }

    /**
     * checked exception 在事务回调完成后对应 status=3 时，Producer 返回明确回滚。
     */
    @Test
    public void executeUsesRollbackStateAfterCheckedException() {
        final StockLogDO stockLog = stockLog(3);
        LocalTransactionListener listener = new LocalTransactionListener(
                orderServiceThrowing(new BusinessException(EmBusinessError.UNKNOWN_ERROR)),
                stockLogServiceReturning(stockLog));

        assertEquals(LocalTransactionState.ROLLBACK_MESSAGE,
                listener.executeLocalTransaction(null, transactionArguments("log-checked")));
    }

    /**
     * runtime exception 对应 status=1 时，Producer 保留 UNKNOWN，等待 Broker 继续回查。
     */
    @Test
    public void executeKeepsUnknownWhenRuntimeExceptionLeavesPendingState() {
        LocalTransactionListener listener = new LocalTransactionListener(
                orderServiceThrowing(new IllegalStateException("injected failure")),
                stockLogServiceReturning(stockLog(1)));

        assertEquals(LocalTransactionState.UNKNOW,
                listener.executeLocalTransaction(null, transactionArguments("log-runtime")));
    }

    /**
     * Broker 回查读取的 status=2 和 status=3 与首次执行使用相同映射。
     */
    @Test
    public void checkUsesSameMappingAsExecute() {
        final StockLogDO stockLog = stockLog(2);
        LocalTransactionListener listener = new LocalTransactionListener(
                orderServiceReturningSuccess(), stockLogServiceReturning(stockLog));

        assertEquals(LocalTransactionState.COMMIT_MESSAGE, listener.checkLocalTransaction(message("log-check")));
        stockLog.setStatus(3);
        assertEquals(LocalTransactionState.ROLLBACK_MESSAGE, listener.checkLocalTransaction(message("log-check")));
        stockLog.setStatus(1);
        assertEquals(LocalTransactionState.UNKNOW, listener.checkLocalTransaction(message("log-check")));
    }

    /**
     * 空消息、空流水和不存在的流水不能被推断为回滚。
     */
    @Test
    public void missingStateRemainsUnknown() {
        LocalTransactionListener listener = new LocalTransactionListener(
                orderServiceReturningSuccess(), stockLogServiceReturning(null));

        assertEquals(LocalTransactionState.UNKNOW, listener.resolveLocalTransactionState(null));
        assertEquals(LocalTransactionState.UNKNOW, listener.resolveLocalTransactionState("missing"));
        assertEquals(LocalTransactionState.UNKNOW, listener.checkLocalTransaction(null));
    }

    /**
     * 构造指定持久化状态的库存流水替身。
     */
    private static StockLogDO stockLog(int status) {
        StockLogDO stockLog = new StockLogDO();
        stockLog.setStatus(status);
        return stockLog;
    }

    /**
     * 构造 executeLocalTransaction 所需的下单参数。
     */
    private static Map<String, Object> transactionArguments(String stockLogId) {
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("userId", 23);
        arguments.put("itemId", 7);
        arguments.put("promoId", null);
        arguments.put("amount", 1);
        arguments.put("stockLogId", stockLogId);
        return arguments;
    }

    /**
     * 构造包含库存流水编号的 Broker 回查消息。
     */
    private static MessageExt message(String stockLogId) {
        MessageExt message = new MessageExt();
        message.setBody(("{\"stockLogId\":\"" + stockLogId + "\"}")
                .getBytes(Charset.forName("UTF-8")));
        return message;
    }

    /**
     * 构造固定返回指定流水记录的状态服务替身。
     */
    private static StockLogService stockLogServiceReturning(final StockLogDO stockLog) {
        return stub(StockLogService.class, (proxy, method, args) -> {
            if (method.getName().equals("getById")) {
                return stockLog;
            }
            if (method.getName().equals("markRollbackIfPending")) {
                return true;
            }
            throw new AssertionError("Unexpected stock log call: " + method.getName());
        });
    }

    /**
     * 构造成功返回订单模型的订单服务替身。
     */
    private static OrderService orderServiceReturningSuccess() {
        return stub(OrderService.class, (proxy, method, args) -> {
            if (method.getName().equals("createOrder")) {
                return new OrderModel();
            }
            throw new AssertionError("Unexpected order call: " + method.getName());
        });
    }

    /**
     * 构造抛出指定异常的订单服务替身。
     */
    private static OrderService orderServiceThrowing(final Exception failure) {
        return stub(OrderService.class, (proxy, method, args) -> {
            if (method.getName().equals("createOrder")) {
                throw failure;
            }
            throw new AssertionError("Unexpected order call: " + method.getName());
        });
    }

    /**
     * 用 JDK 动态代理构造最小依赖替身，避免引入额外测试框架。
     */
    private static <T> T stub(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
