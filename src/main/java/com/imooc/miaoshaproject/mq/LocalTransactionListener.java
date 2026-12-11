package com.imooc.miaoshaproject.mq;

import com.alibaba.fastjson.JSON;
import com.imooc.miaoshaproject.dataobject.StockLogDO;
import com.imooc.miaoshaproject.service.OrderService;
import com.imooc.miaoshaproject.service.StockLogService;
import com.imooc.miaoshaproject.service.model.OrderModel;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.client.producer.LocalTransactionState;
import org.apache.rocketmq.client.producer.TransactionListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

import java.nio.charset.Charset;
import java.util.Collections;
import java.util.Map;

/**
 * RocketMQ 事务消息的本地事务执行器和回查器。
 *
 * 本地事务由 OrderService 创建订单，最终 MQ 状态由 stock_log 的持久化状态决定。
 * 这样首次执行和 Broker 后续回查都使用同一套状态映射，不再按异常类型直接改写流水。
 */
@Component
public class LocalTransactionListener implements TransactionListener {

    private static final Logger LOGGER = LoggerFactory.getLogger(LocalTransactionListener.class);

    private static final int STATUS_PENDING = 1;
    private static final int STATUS_COMMITTED = 2;
    private static final int STATUS_ROLLED_BACK = 3;

    private final OrderService orderService;
    private final StockLogService stockLogService;

    @Autowired
    public LocalTransactionListener(@Lazy OrderService orderService, StockLogService stockLogService) {
        // MQ Producer 启动时要先装配 Listener；订单服务在事务消息到达后才会调用，延迟解析可打断启动期循环依赖。
        this.orderService = orderService;
        this.stockLogService = stockLogService;
    }

    /**
     * 半消息发送成功后执行订单本地事务，并依据落库状态返回 MQ 事务状态。
     *
     * 异常只说明本地调用没有正常返回，不能单独证明数据库最终状态。事务回调完成后，
     * 通过 stock_log 读取 status=2、status=3 或待确认状态，再交给 RocketMQ 决定后续动作。
     *
     * @param msg 半消息
     * @param arg 传递给订单服务的下单参数
     * @return COMMIT、ROLLBACK 或 UNKNOWN
     */
    @Override
    public LocalTransactionState executeLocalTransaction(Message msg, Object arg) {
        String stockLogId = readStockLogId(arg);
        OrderModel order = null;
        try {
            Map<?, ?> arguments = arg instanceof Map ? (Map<?, ?>) arg : Collections.emptyMap();
            Integer itemId = toInteger(arguments.get("itemId"));
            Integer promoId = toInteger(arguments.get("promoId"));
            Integer userId = toInteger(arguments.get("userId"));
            Integer amount = toInteger(arguments.get("amount"));
            order = orderService.createOrder(userId, itemId, promoId, amount, stockLogId);
        } catch (Exception e) {
            LOGGER.warn("本地下单事务抛出异常，等待流水状态确认，stockLogId={}", stockLogId, e);
        }

        LocalTransactionState state = resolveLocalTransactionState(stockLogId);
        if (state == LocalTransactionState.COMMIT_MESSAGE && order != null) {
            // 只有持久化状态也确认提交后，才记录已提交日志，避免日志异常影响事务判断。
            LOGGER.info("Order committed, userId={}, orderId={}, stockLogId={}",
                    order.getUserId(), order.getId(), stockLogId);
        }
        return state;
    }

    /**
     * Broker 回查本地事务时读取同一条库存流水，并复用统一状态解析逻辑。
     *
     * @param msg Broker 发来的回查消息
     * @return COMMIT、ROLLBACK 或 UNKNOWN
     */
    @Override
    public LocalTransactionState checkLocalTransaction(MessageExt msg) {
        if (msg == null || msg.getBody() == null) {
            return LocalTransactionState.UNKNOW;
        }
        try {
            String jsonString = new String(msg.getBody(), Charset.forName("UTF-8"));
            Map<String, Object> map = JSON.parseObject(jsonString, Map.class);
            return resolveLocalTransactionState(readStockLogId(map));
        } catch (RuntimeException e) {
            LOGGER.warn("解析本地事务回查消息失败，继续返回 UNKNOWN", e);
            return LocalTransactionState.UNKNOW;
        }
    }

    /**
     * 将持久化流水状态转换为 RocketMQ 事务状态。
     *
     * status=1、空记录、空状态和未定义状态都只能返回 UNKNOWN，不能把缺少证据的状态猜成回滚。
     *
     * @param stockLogId 库存流水编号
     * @return 与持久化事实对应的 MQ 状态
     */
    LocalTransactionState resolveLocalTransactionState(String stockLogId) {
        if (stockLogId == null || stockLogId.trim().isEmpty()) {
            return LocalTransactionState.UNKNOW;
        }
        try {
            StockLogDO stockLog = stockLogService.getById(stockLogId);
            if (stockLog == null || stockLog.getStatus() == null) {
                return LocalTransactionState.UNKNOW;
            }
            if (stockLog.getStatus() == STATUS_COMMITTED) {
                return LocalTransactionState.COMMIT_MESSAGE;
            }
            if (stockLog.getStatus() == STATUS_ROLLED_BACK) {
                return LocalTransactionState.ROLLBACK_MESSAGE;
            }
            if (stockLog.getStatus() == STATUS_PENDING) {
                return LocalTransactionState.UNKNOW;
            }
            return LocalTransactionState.UNKNOW;
        } catch (RuntimeException e) {
            // 回查读取失败时保留 UNKNOWN，让 Broker 后续继续回查，而不是猜测最终结果。
            LOGGER.warn("读取本地事务流水失败，继续返回 UNKNOWN，stockLogId={}", stockLogId, e);
            return LocalTransactionState.UNKNOW;
        }
    }

    /**
     * 从本地事务参数中读取库存流水编号，参数格式不正确时返回 null。
     */
    private String readStockLogId(Object arguments) {
        if (!(arguments instanceof Map)) {
            return null;
        }
        return readStockLogId((Map<?, ?>) arguments);
    }

    /**
     * 从 Map 参数读取库存流水编号。
     */
    private String readStockLogId(Map<?, ?> arguments) {
        Object value = arguments.get("stockLogId");
        return value == null ? null : String.valueOf(value);
    }

    /**
     * 将 RocketMQ 参数中的数值转换为订单服务需要的 Integer。
     */
    private Integer toInteger(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        return Integer.valueOf(String.valueOf(value));
    }
}
