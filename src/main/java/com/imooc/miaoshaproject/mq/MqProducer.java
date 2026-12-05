package com.imooc.miaoshaproject.mq;

import com.alibaba.fastjson.JSON;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.imooc.miaoshaproject.dataobject.StockLogDO;
import com.imooc.miaoshaproject.error.BusinessException;
import com.imooc.miaoshaproject.service.ItemService;
import com.imooc.miaoshaproject.service.OrderService;
import com.imooc.miaoshaproject.service.impl.StockLogService;
import com.imooc.miaoshaproject.service.impl.StockRecoveryService;
import com.imooc.miaoshaproject.service.impl.StockReservation;
import com.imooc.miaoshaproject.service.model.OrderModel;
import com.imooc.miaoshaproject.service.model.OrderTransactionOutcome;
import org.apache.rocketmq.client.exception.MQBrokerException;
import org.apache.rocketmq.client.exception.MQClientException;
import org.apache.rocketmq.client.producer.*;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.remoting.exception.RemotingException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.annotation.PostConstruct;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** Sends stock messages and resolves RocketMQ transactions from the local order verdict. */
@Component
public class MqProducer {

    private static final Logger LOGGER = LoggerFactory.getLogger(MqProducer.class);
    private static final ObjectMapper JSON_READER = new ObjectMapper();

    private DefaultMQProducer producer;

    private TransactionMQProducer transactionMQProducer;

    @Value("${mq.nameserver.addr}")
    private String nameAddr;

    @Value("${mq.topicname}")
    private String topicName;


    @Autowired
    private OrderService orderService;

    @Autowired
    private StockLogService stockLogs;

    @Autowired
    private ItemService itemService;

    @Autowired
    private StockReservation reservations;

    @Autowired
    private StockRecoveryService recovery;

    final TransactionListener orderTransactions = new TransactionListener() {
        @Override
        public LocalTransactionState executeLocalTransaction(Message msg, Object arg) {
            OrderAttempt attempt = (OrderAttempt) arg;
            attempt.entered = true;
            return executeLocalOrder(attempt.userId, attempt.itemId, attempt.promoId, attempt.amount, attempt.stockLogId);
        }

        @Override
        public LocalTransactionState checkLocalTransaction(MessageExt msg) {
            return checkOrderMessage(msg);
        }
    };

    @PostConstruct
    public void init() throws MQClientException {
        producer = new DefaultMQProducer("producer_group");
        producer.setNamesrvAddr(nameAddr);
        producer.start();

        transactionMQProducer = new TransactionMQProducer("transaction_producer_group");
        transactionMQProducer.setNamesrvAddr(nameAddr);
        transactionMQProducer.setTransactionListener(orderTransactions);
        transactionMQProducer.start();
    }

    LocalTransactionState executeLocalOrder(Integer userId, Integer itemId, Integer promoId,
                                           Integer amount, String stockLogId) {
        OrderTransactionOutcome outcome = new OrderTransactionOutcome();
        try {
            OrderModel order = orderService.createOrder(userId, itemId, promoId, amount, stockLogId, outcome);
            if (outcome.isCommitted()) {
                LOGGER.info("Order committed, userId={}, orderId={}, stockLogId={}", userId, order.getId(), stockLogId);
                return LocalTransactionState.COMMIT_MESSAGE;
            }
        } catch (BusinessException e) {
            LOGGER.info("Order rejected in local transaction, stockLogId={}, code={}", stockLogId, e.getErrCode());
        } catch (RuntimeException e) {
            LOGGER.warn("Order transaction exited with an exception, stockLogId={}", stockLogId, e);
        }
        if (!outcome.isRolledBack()) {
            return transactionState(stockLogId);
        }

        LocalTransactionState state = closePendingOrder(stockLogId);
        if (state == LocalTransactionState.ROLLBACK_MESSAGE && reservations.supports(itemId, amount)) {
            // A timed-out Redis call may still have reserved stock. The receipt adjudicates the release.
            try {
                recovery.release(stockLogId, itemId, amount, promoId);
            } catch (RuntimeException e) {
                LOGGER.warn("Stock recovery review, step=release, stockLogId={}, itemId={}", stockLogId, itemId, e);
            }
        } else if (outcome.wasRedisDeducted()) {
            // The original Redis path has no deduplication. A missing reply must never trigger a second increment.
            try {
                itemService.increaseStock(itemId, amount);
            } catch (Exception e) {
                LOGGER.warn("Redis restore result uncertain, stockLogId={}, itemId={}, amount={}",
                        stockLogId, itemId, amount, e);
            }
        }
        return state;
    }

    LocalTransactionState checkOrderMessage(MessageExt msg) {
        try {
            JsonNode body = JSON_READER.readTree(msg.getBody());
            JsonNode id = body == null ? null : body.get("stockLogId");
            if (id != null && id.isTextual() && !id.asText().trim().isEmpty() && id.asText().length() <= 64) {
                LocalTransactionState state = transactionState(id.asText());
                LOGGER.info("Broker transaction check, stockLogId={}, state={}", id.asText(), state);
                return state;
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.warn("Invalid transaction check message, msgId={}", msg.getMsgId());
        }
        return LocalTransactionState.UNKNOW;
    }

    public LocalTransactionState transactionState(String stockLogId) {
        try {
            return stateOf(stockLogs.read(stockLogId));
        } catch (RuntimeException e) {
            LOGGER.warn("Cannot read local order verdict, stockLogId={}", stockLogId, e);
            return LocalTransactionState.UNKNOW;
        }
    }

    public LocalTransactionState closePendingOrder(String stockLogId) {
        try {
            return stateOf(stockLogs.closeAndRead(stockLogId));
        } catch (RuntimeException e) {
            LOGGER.warn("Cannot read local order verdict after close, stockLogId={}", stockLogId, e);
            return LocalTransactionState.UNKNOW;
        }
    }

    public static LocalTransactionState stateOf(StockLogDO log) {
        if (log != null && Integer.valueOf(StockLogDO.COMMITTED).equals(log.getStatus())) {
            return LocalTransactionState.COMMIT_MESSAGE;
        }
        if (log != null && Integer.valueOf(StockLogDO.FAILED).equals(log.getStatus())) {
            return LocalTransactionState.ROLLBACK_MESSAGE;
        }
        return LocalTransactionState.UNKNOW;
    }

    public LocalTransactionState transactionAsyncReduceStock(Integer userId, Integer itemId, Integer promoId,
                                                              Integer amount, String stockLogId) {
        Map<String,Object> body = new HashMap<>();
        body.put("itemId", itemId);
        body.put("amount", amount);
        body.put("stockLogId", stockLogId);
        Message message = new Message(topicName, "increase", stockLogId,
                JSON.toJSONString(body).getBytes(StandardCharsets.UTF_8));
        OrderAttempt attempt = new OrderAttempt(userId, itemId, promoId, amount, stockLogId);
        try {
            TransactionSendResult result = transactionMQProducer.sendMessageInTransaction(message, attempt);
            if (attempt.entered && result.getLocalTransactionState() != LocalTransactionState.UNKNOW
                    && result.getLocalTransactionState() != null) {
                // This is the local verdict. The SDK sends the end-transaction command one-way.
                return result.getLocalTransactionState();
            }
        } catch (MQClientException | RuntimeException e) {
            LOGGER.warn("Transactional send did not complete normally, stockLogId={}, callbackEntered={}",
                    stockLogId, attempt.entered, e);
        }
        // RocketMQ 4.3.0 calls the local listener synchronously after SEND_OK.
        return attempt.entered ? transactionState(stockLogId) : closePendingOrder(stockLogId);
    }

    private static final class OrderAttempt {
        private final Integer userId;
        private final Integer itemId;
        private final Integer promoId;
        private final Integer amount;
        private final String stockLogId;
        private boolean entered;

        private OrderAttempt(Integer userId, Integer itemId, Integer promoId, Integer amount, String stockLogId) {
            this.userId = userId;
            this.itemId = itemId;
            this.promoId = promoId;
            this.amount = amount;
            this.stockLogId = stockLogId;
        }
    }

    //同步库存扣减消息
    //普通异步消息（asyncReduceStock）：发一条消息让消费者去扣数据库库存
    public boolean asyncReduceStock(Integer itemId,Integer amount)  {
        Map<String,Object> bodyMap = new HashMap<>();
        bodyMap.put("itemId",itemId);
        bodyMap.put("amount",amount);

        Message message = new Message(topicName,"increase",
                JSON.toJSON(bodyMap).toString().getBytes(StandardCharsets.UTF_8));
        try {
            producer.send(message);
        } catch (MQClientException e) {
            e.printStackTrace();
            return false;
        } catch (RemotingException e) {
            e.printStackTrace();
            return false;
        } catch (MQBrokerException e) {
            e.printStackTrace();
            return false;
        } catch (InterruptedException e) {
            e.printStackTrace();
            return false;
        }
        return true;
    }
}
