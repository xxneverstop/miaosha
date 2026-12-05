package com.imooc.miaoshaproject.mq;

import com.imooc.miaoshaproject.dao.StockLogDOMapper;
import com.imooc.miaoshaproject.dataobject.StockLogDO;
import com.imooc.miaoshaproject.service.ItemService;
import com.imooc.miaoshaproject.service.OrderService;
import com.imooc.miaoshaproject.service.impl.StockLogService;
import com.imooc.miaoshaproject.service.impl.StockReservation;
import com.imooc.miaoshaproject.service.model.OrderModel;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.producer.LocalTransactionState;
import org.apache.rocketmq.client.producer.TransactionMQProducer;
import org.apache.rocketmq.client.producer.TransactionSendResult;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageExt;
import org.junit.Test;
import org.springframework.transaction.support.TransactionSynchronization;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.apache.rocketmq.client.producer.LocalTransactionState.COMMIT_MESSAGE;
import static org.apache.rocketmq.client.producer.LocalTransactionState.ROLLBACK_MESSAGE;
import static org.apache.rocketmq.client.producer.LocalTransactionState.UNKNOW;
import static org.junit.Assert.assertEquals;

/** Exercises local, send and Broker-check outcomes without depending on a RocketMQ connection. */
public class MqProducerTest {
    @Test
    public void readsDurableStateAfterUncertainCommitWithoutRestoringRedis() throws Exception {
        AtomicInteger read = new AtomicInteger();
        MqProducer producer = producer(stub(StockLogDOMapper.class, (proxy, method, args) -> {
            assertEquals("selectByPrimaryKey", method.getName());
            switch (read.incrementAndGet()) {
                case 1: throw new IllegalStateException("primary unavailable");
                case 2: return stockLog(StockLogDO.PENDING);
                case 3: return stockLog(StockLogDO.COMMITTED);
                default: return stockLog(StockLogDO.FAILED);
            }
        }));
        set(producer, "orderService", (OrderService) (user, item, promo, amount, id, outcome) -> {
            outcome.redisDeducted();
            outcome.completed(TransactionSynchronization.STATUS_UNKNOWN);
            throw new IllegalStateException("commit reply lost");
        });
        set(producer, "itemService", stub(ItemService.class, (proxy, method, args) -> {
            throw new AssertionError("Unknown commit result must preserve stock");
        }));
        MessageExt half = new MessageExt();
        half.setBody("{\"stockLogId\":\"s1\"}".getBytes(StandardCharsets.UTF_8));
        assertEquals(UNKNOW, producer.executeLocalOrder(1, 2, null, 1, "s1"));
        assertEquals(UNKNOW, producer.orderTransactions.checkLocalTransaction(half));
        assertEquals(COMMIT_MESSAGE, producer.orderTransactions.checkLocalTransaction(half));
        assertEquals(ROLLBACK_MESSAGE, producer.orderTransactions.checkLocalTransaction(half));
    }

    @Test
    public void localCommitDoesNotRequireBrokerOrConsumerAcknowledgement() throws Exception {
        MqProducer producer = producer(stub(StockLogDOMapper.class, (proxy, method, args) -> {
            throw new AssertionError("Commit evidence comes from the local transaction");
        }));
        set(producer, "orderService", (OrderService) (user, item, promo, amount, id, outcome) -> {
            OrderModel order = new OrderModel();
            order.setId("confirmed-order");
            outcome.completed(TransactionSynchronization.STATUS_COMMITTED);
            return order;
        });
        // RocketMQ returns the callback verdict even when the one-way COMMIT could not be sent.
        set(producer, "transactionMQProducer", new TransactionMQProducer() {
            @Override
            public TransactionSendResult sendMessageInTransaction(Message message, Object arg) {
                LocalTransactionState local = producer.orderTransactions.executeLocalTransaction(message, arg);
                TransactionSendResult result = new TransactionSendResult();
                result.setLocalTransactionState(local);
                return result;
            }
        });
        assertEquals(COMMIT_MESSAGE, producer.transactionAsyncReduceStock(1, 2, null, 1, "s2"));
    }

    @Test
    public void closesUnstartedOrderEvenWhenBrokerMayHaveTheHalfMessage() throws Exception {
        AtomicInteger status = new AtomicInteger(StockLogDO.PENDING);
        MqProducer producer = producer(stub(StockLogDOMapper.class, (proxy, method, args) -> {
            if (method.getName().equals("closePending")) {
                return status.compareAndSet(StockLogDO.PENDING, StockLogDO.FAILED) ? 1 : 0;
            }
            return stockLog(status.get());
        }));
        set(producer, "orderService", (OrderService) (user, item, promo, amount, id, outcome) -> {
            throw new AssertionError("Failed half send must not invoke the callback");
        });
        set(producer, "transactionMQProducer", new TransactionMQProducer() {
            @Override
            public TransactionSendResult sendMessageInTransaction(Message message, Object arg) throws MQClientException {
                throw new MQClientException("half send reply lost", null);
            }
        });
        assertEquals(ROLLBACK_MESSAGE, producer.transactionAsyncReduceStock(1, 2, null, 1, "s3"));
        assertEquals(ROLLBACK_MESSAGE, producer.transactionState("s3"));
    }

    static MqProducer producer(StockLogDOMapper mapper) throws Exception {
        MqProducer producer = new MqProducer();
        StockReservation reservations = new StockReservation(null, "redis", true);
        set(producer, "stockLogs", new StockLogService(mapper, reservations));
        set(producer, "reservations", reservations);
        set(producer, "topicName", "fixture");
        return producer;
    }

    private static StockLogDO stockLog(int status) {
        StockLogDO log = new StockLogDO();
        log.setStatus(status);
        return log;
    }

    static <T> T stub(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }

    static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
