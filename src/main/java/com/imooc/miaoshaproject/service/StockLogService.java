package com.imooc.miaoshaproject.service;

import com.imooc.miaoshaproject.dataobject.StockLogDO;

/**
 * 负责读取库存流水和记录本地事务的明确回滚状态。
 *
 * 该服务位于下单事务回调与 RocketMQ 本地事务回查之间，统一提供可持久化的
 * stock_log 状态事实。状态为 3 的写入由实现类通过独立事务提交。
 */
public interface StockLogService {

    /**
     * 按流水编号读取当前状态，供 Producer 执行结果和 Broker 回查共同使用。
     *
     * @param stockLogId 库存流水编号
     * @return 流水记录，找不到时返回 null
     */
    StockLogDO getById(String stockLogId);

    /**
     * 将仍在处理中的流水从 status=1 条件更新为 status=3。
     *
     * @param stockLogId 库存流水编号
     * @return 是否实际完成了 1 到 3 的状态转换
     */
    boolean markRollbackIfPending(String stockLogId);
}
