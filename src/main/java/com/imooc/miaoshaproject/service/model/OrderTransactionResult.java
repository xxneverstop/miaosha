package com.imooc.miaoshaproject.service.model;

/**
 * 表达下单请求和事务型消息对调用方可确认的结果。
 *
 * SUCCESS 表示订单事务已确认提交（携带 orderId），FAILED 表示已确认回滚，
 * PENDING 表示当前仍在排队、处理中或 MQ 事务状态尚未确认。
 * requestId 用于串联重试与查单，stockLogId 用于关联库存流水和 Broker 回查。
 */
public final class OrderTransactionResult {

    public enum State {
        SUCCESS,
        FAILED,
        PENDING
    }

    private final State state;
    private final String requestId;
    private final String stockLogId;
    private final String orderId;
    private final Integer failCode;

    private OrderTransactionResult(State state, String requestId, String stockLogId, String orderId) {
        this(state, requestId, stockLogId, orderId, null);
    }

    private OrderTransactionResult(State state, String requestId, String stockLogId, String orderId, Integer failCode) {
        this.state = state;
        this.requestId = requestId;
        this.stockLogId = stockLogId;
        this.orderId = orderId;
        this.failCode = failCode;
    }

    /**
     * 创建已确认成功的结果（兼容仅提供流水编号的调用方）。
     */
    public static OrderTransactionResult success(String stockLogId) {
        return new OrderTransactionResult(State.SUCCESS, null, stockLogId, null);
    }

    /**
     * 创建包含请求号、流水编号和订单号的已确认成功结果。
     */
    public static OrderTransactionResult success(String requestId, String stockLogId, String orderId) {
        return new OrderTransactionResult(State.SUCCESS, requestId, stockLogId, orderId);
    }

    /**
     * 创建已确认失败的结果（兼容仅提供流水编号的调用方）。
     */
    public static OrderTransactionResult failed(String stockLogId) {
        return new OrderTransactionResult(State.FAILED, null, stockLogId, null);
    }

    /**
     * 创建包含请求号和流水编号的已确认失败结果。
     */
    public static OrderTransactionResult failed(String requestId, String stockLogId) {
        return new OrderTransactionResult(State.FAILED, requestId, stockLogId, null);
    }

    /**
     * 创建带持久化失败码的结果，保证首次响应和按请求号查单一致。
     */
    public static OrderTransactionResult failed(String requestId, String stockLogId, Integer failCode) {
        return new OrderTransactionResult(State.FAILED, requestId, stockLogId, null, failCode);
    }

    /**
     * 创建待确认结果（兼容仅提供流水编号的调用方）。
     */
    public static OrderTransactionResult pending(String stockLogId) {
        return new OrderTransactionResult(State.PENDING, null, stockLogId, null);
    }

    /**
     * 创建包含请求号和可选流水编号的待确认结果；队列等待超时时 stockLogId 可能为 null。
     */
    public static OrderTransactionResult pending(String requestId, String stockLogId) {
        return new OrderTransactionResult(State.PENDING, requestId, stockLogId, null);
    }

    public State getState() {
        return state;
    }

    public String getRequestId() {
        return requestId;
    }

    public String getStockLogId() {
        return stockLogId;
    }

    public String getOrderId() {
        return orderId;
    }

    public Integer getFailCode() {
        return failCode;
    }
}
