package com.imooc.miaoshaproject.service.impl;

import com.imooc.miaoshaproject.dao.StockLogDOMapper;
import com.imooc.miaoshaproject.dao.StockLogStatusMapper;
import com.imooc.miaoshaproject.dataobject.StockLogDO;
import com.imooc.miaoshaproject.service.StockLogService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 库存流水状态服务。
 *
 * 查询方法为 Producer 执行和回查提供状态事实。回滚标记方法在事务完成回调中执行，
 * 此时原始订单事务已经结束，因此必须通过 REQUIRES_NEW 开启新的数据库事务提交状态。
 */
@Service
public class StockLogServiceImpl implements StockLogService {

    @Autowired
    private StockLogDOMapper stockLogDOMapper;

    @Autowired
    private StockLogStatusMapper stockLogStatusMapper;

    /**
     * 读取库存流水当前状态。
     *
     * @param stockLogId 库存流水编号
     * @return 流水记录，找不到时返回 null
     */
    @Override
    public StockLogDO getById(String stockLogId) {
        if (stockLogId == null || stockLogId.trim().isEmpty()) {
            return null;
        }
        return stockLogDOMapper.selectByPrimaryKey(stockLogId);
    }

    /**
     * 在原始下单事务之外提交明确回滚状态。
     *
     * 条件更新只接受 status=1，保护已经提交的 status=2，也让重复失败回调保持幂等。
     * 返回 false 只表示本次没有完成 1 到 3 的实际更新，调用方仍可通过查询判断最终状态。
     *
     * @param stockLogId 库存流水编号
     * @return 是否实际更新了一行
     */
    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public boolean markRollbackIfPending(String stockLogId) {
        if (stockLogId == null || stockLogId.trim().isEmpty()) {
            return false;
        }
        return stockLogStatusMapper.markRollbackIfPending(stockLogId) == 1;
    }
}
