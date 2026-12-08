package com.imooc.miaoshaproject.service.model;

/**
 * 表达事务型下单消息对调用方可确认的结果。
 *
 * SUCCESS 表示本地事务已确认提交，FAILED 表示已确认回滚，PENDING 表示当前无法确认最终状态。
 * stockLogId 用于关联待确认的库存流水，帮助日志、回查和后续人工处理定位同一请求。
 */
public final class OrderTransactionResult {

    public enum State {
        SUCCESS,
        FAILED,
        PENDING
    }

    private final State state;
    private final String stockLogId;

    private OrderTransactionResult(State state, String stockLogId) {
        this.state = state;
        this.stockLogId = stockLogId;
    }

    /**
     * 创建已确认成功的结果。
     *
     * @param stockLogId 库存流水编号
     * @return 成功结果
     */
    public static OrderTransactionResult success(String stockLogId) {
        return new OrderTransactionResult(State.SUCCESS, stockLogId);
    }

    /**
     * 创建已确认失败的结果。
     *
     * @param stockLogId 库存流水编号
     * @return 失败结果
     */
    public static OrderTransactionResult failed(String stockLogId) {
        return new OrderTransactionResult(State.FAILED, stockLogId);
    }

    /**
     * 创建待确认结果。
     *
     * @param stockLogId 库存流水编号
     * @return 待确认结果
     */
    public static OrderTransactionResult pending(String stockLogId) {
        return new OrderTransactionResult(State.PENDING, stockLogId);
    }

    /**
     * @return 可确认的事务结果状态
     */
    public State getState() {
        return state;
    }

    /**
     * @return 关联的库存流水编号
     */
    public String getStockLogId() {
        return stockLogId;
    }
}
