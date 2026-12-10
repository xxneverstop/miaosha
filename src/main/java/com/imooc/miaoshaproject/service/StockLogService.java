package com.imooc.miaoshaproject.service;

import com.imooc.miaoshaproject.dataobject.StockLogDO;

/**
 * 负责库存流水的请求幂等登记、状态读取与事务状态流转。
 *
 * 该服务连接下单入口预查、工作线程并发防重、订单本地事务提交以及 RocketMQ 本地事务回查，
 * 统一提供可持久化的 stock_log 状态事实。
 */
public interface StockLogService {

    /**
     * 表达一次流水登记的结果：是本次新建成功，还是命中并发唯一键冲突后回查到的已有流水。
     */
    final class CreateResult {
        private final boolean created;
        private final StockLogDO stockLog;

        private CreateResult(boolean created, StockLogDO stockLog) {
            this.created = created;
            this.stockLog = stockLog;
        }

        /**
         * 构造本次新建成功的流水结果。
         */
        public static CreateResult created(StockLogDO stockLog) {
            return new CreateResult(true, stockLog);
        }

        /**
         * 构造并发冲突后回查到的已有流水结果。
         */
        public static CreateResult existing(StockLogDO stockLog) {
            return new CreateResult(false, stockLog);
        }

        public boolean isCreated() {
            return created;
        }

        public StockLogDO getStockLog() {
            return stockLog;
        }
    }

    /**
     * 按流水编号读取完整流水记录，供 Producer 执行结果和 Broker 回查共同使用。
     *
     * @param stockLogId 库存流水编号
     * @return 流水记录，找不到时返回 null
     */
    StockLogDO getById(String stockLogId);

    /**
     * 按用户编号和客户端请求号读取已有流水，供入口预查与查单接口使用。
     *
     * @param userId 下单用户编号
     * @param requestId 客户端请求号
     * @return 流水记录，找不到时返回 null
     */
    StockLogDO getByUserAndRequestId(Integer userId, String requestId);

    /**
     * 登记 status=1 的初始库存流水；若并发命中 (user_id, request_id) 唯一索引冲突，则回查原记录。
     *
     * @param userId 下单用户编号
     * @param requestId 客户端请求号
     * @param promoId 活动编号，普通下单传 null 时规范化为 0
     * @param itemId 商品编号
     * @param amount 购买数量
     * @return 本次新建结果或冲突回查到的已有流水
     */
    CreateResult createOrFind(Integer userId, String requestId, Integer promoId, Integer itemId, Integer amount);

    /**
     * 在当前订单本地事务中将处理中流水从 status=1 条件更新为 status=2 并绑定订单号。
     *
     * @param stockLogId 库存流水编号
     * @param orderId 订单号
     * @return 是否实际完成了 1 到 2 的原子更新
     */
    boolean markCommittedIfPending(String stockLogId, String orderId);

    /**
     * 在独立事务中将仍在处理中的流水从 status=1 条件更新为 status=3。
     *
     * @param stockLogId 库存流水编号
     * @param failCode 明确失败的业务码，其他回滚可为空
     * @return 是否实际完成了 1 到 3 的状态转换
     */
    boolean markRollbackIfPending(String stockLogId, Integer failCode);
}
