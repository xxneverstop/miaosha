package com.imooc.miaoshaproject.mq;

import com.alibaba.fastjson.JSON;
import com.imooc.miaoshaproject.dataobject.StockLogDO;
import com.imooc.miaoshaproject.service.StockLogService;
import com.imooc.miaoshaproject.service.model.OrderTransactionResult;
import org.apache.rocketmq.client.exception.MQBrokerException;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.LocalTransactionState;
import org.apache.rocketmq.client.producer.TransactionMQProducer;
import org.apache.rocketmq.client.producer.TransactionSendResult;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.remoting.exception.RemotingException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import java.nio.charset.Charset;
import java.util.HashMap;
import java.util.Map;

/**
 * 管理普通消息和事务消息 Producer。
 *
 * 事务消息的本地事务执行与 Broker 回查由 LocalTransactionListener 负责，
 * 本类只负责 Producer 生命周期、消息构造和 MQ 结果到业务三态结果的转换。
 */
@Component
public class MqProducer {

    private static final Logger LOGGER = LoggerFactory.getLogger(MqProducer.class);

    private DefaultMQProducer producer;

    private TransactionMQProducer transactionMQProducer;

    @Value("${mq.nameserver.addr}")
    private String nameAddr;

    @Value("${mq.topicname}")
    private String topicName;

    @Autowired
    private LocalTransactionListener localTransactionListener;

    @Autowired
    private StockLogService stockLogService;

    /**
     * 初始化普通 Producer 和事务 Producer，并注册本地事务监听器。
     *
     * @throws MQClientException Producer 启动失败
     */
    @PostConstruct
    public void init() throws MQClientException {
        producer = new DefaultMQProducer("producer_group");
        producer.setNamesrvAddr(nameAddr);
        producer.start();

        transactionMQProducer = new TransactionMQProducer("transaction_producer_group");
        transactionMQProducer.setNamesrvAddr(nameAddr);
        // 监听器在事务 Producer 启动前注册，保证半消息发送后能执行本地事务和回查。
        transactionMQProducer.setTransactionListener(localTransactionListener);
        transactionMQProducer.start();
    }

    /**
     * 发送库存同步事务消息（兼容不传 requestId 的旧调用）。
     */
    public OrderTransactionResult transactionAsyncReduceStock(Integer userId, Integer itemId, Integer promoId,
                                                               Integer amount, String stockLogId) {
        return transactionAsyncReduceStock(userId, itemId, promoId, amount, stockLogId, null);
    }

    /**
     * 发送库存同步事务消息，并保留成功（含 orderId）、明确失败和待确认三种业务结果。
     *
     * @param userId 用户编号
     * @param itemId 商品编号
     * @param promoId 活动编号
     * @param amount 购买数量
     * @param stockLogId 库存流水编号
     * @param requestId 客户端请求号
     * @return 事务型下单结果
     */
    public OrderTransactionResult transactionAsyncReduceStock(Integer userId, Integer itemId, Integer promoId,
                                                               Integer amount, String stockLogId, String requestId) {
        Map<String, Object> bodyMap = new HashMap<>();
        bodyMap.put("itemId", itemId);
        bodyMap.put("amount", amount);
        bodyMap.put("stockLogId", stockLogId);

        Map<String, Object> argsMap = new HashMap<>();
        argsMap.put("itemId", itemId);
        argsMap.put("amount", amount);
        argsMap.put("userId", userId);
        argsMap.put("promoId", promoId);
        argsMap.put("stockLogId", stockLogId);

        Message message = new Message(topicName, "increase",
                JSON.toJSON(bodyMap).toString().getBytes(Charset.forName("UTF-8")));
        TransactionSendResult sendResult;
        try {
            sendResult = transactionMQProducer.sendMessageInTransaction(message, argsMap);
        } catch (MQClientException e) {
            // 发送异常无法证明订单事务已经回滚，保留待确认结果并交给后续回查或人工处理。
            LOGGER.warn("事务消息发送结果未知，stockLogId={}, requestId={}", stockLogId, requestId, e);
            return OrderTransactionResult.pending(requestId, stockLogId);
        }

        if (sendResult == null || sendResult.getLocalTransactionState() == null) {
            return OrderTransactionResult.pending(requestId, stockLogId);
        }
        LocalTransactionState state = sendResult.getLocalTransactionState();
        if (state == LocalTransactionState.COMMIT_MESSAGE) {
            // 事务已提交，读取流水里原子写入的 orderId 返回给调用方，支撑幂等结果核对。
            StockLogDO stockLog = stockLogService == null ? null : stockLogService.getById(stockLogId);
            String orderId = stockLog == null ? null : stockLog.getOrderId();
            return OrderTransactionResult.success(requestId, stockLogId, orderId);
        }
        if (state == LocalTransactionState.ROLLBACK_MESSAGE) {
            // 回滚原因来自已提交的流水，不能从当前线程的异常推测。
            StockLogDO stockLog = stockLogService == null ? null : stockLogService.getById(stockLogId);
            return OrderTransactionResult.failed(requestId, stockLogId,
                    stockLog == null ? null : stockLog.getFailCode());
        }
        return OrderTransactionResult.pending(requestId, stockLogId);
    }

    /**
     * 发送普通异步库存扣减消息。
     *
     * @param itemId 商品编号
     * @param amount 扣减数量
     * @return 是否成功提交给 MQ 客户端
     */
    public boolean asyncReduceStock(Integer itemId, Integer amount) {
        Map<String, Object> bodyMap = new HashMap<>();
        bodyMap.put("itemId", itemId);
        bodyMap.put("amount", amount);

        Message message = new Message(topicName, "increase",
                JSON.toJSON(bodyMap).toString().getBytes(Charset.forName("UTF-8")));
        try {
            producer.send(message);
        } catch (MQClientException e) {
            LOGGER.warn("普通异步库存消息发送失败，itemId={}, amount={}", itemId, amount, e);
            return false;
        } catch (RemotingException e) {
            LOGGER.warn("普通异步库存消息远程发送失败，itemId={}, amount={}", itemId, amount, e);
            return false;
        } catch (MQBrokerException e) {
            LOGGER.warn("普通异步库存消息被 Broker 拒绝，itemId={}, amount={}", itemId, amount, e);
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOGGER.warn("普通异步库存消息发送被中断，itemId={}, amount={}", itemId, amount, e);
            return false;
        }
        return true;
    }
}
