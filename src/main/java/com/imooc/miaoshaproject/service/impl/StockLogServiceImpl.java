package com.imooc.miaoshaproject.service.impl;

import com.imooc.miaoshaproject.dao.StockLogStatusMapper;
import com.imooc.miaoshaproject.dataobject.StockLogDO;
import com.imooc.miaoshaproject.service.StockLogService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * 库存流水与请求幂等服务实现。
 *
 * 查询与建单登记统一通过手工维护的 StockLogStatusMapper 执行，保证读取完整字段（含 requestId 与 orderId）。
 * 建单遇到 (user_id, request_id) 唯一索引冲突时，在无外层事务的上下文中回查已有记录，避免 rollback-only 问题；
 * 回滚标记在订单事务完成后执行，因此必须通过 REQUIRES_NEW 开启独立事务提交 status=3。
 */
@Service
public class StockLogServiceImpl implements StockLogService {

    private static final Logger LOGGER = LoggerFactory.getLogger(StockLogServiceImpl.class);

    private static final int STATUS_PENDING = 1;

    @Autowired
    private StockLogStatusMapper stockLogStatusMapper;

    /**
     * 按主键读取完整库存流水，供 Producer 组装订单号和 Broker 回查使用。
     *
     * @param stockLogId 库存流水编号
     * @return 流水记录，找不到时返回 null
     */
    @Override
    public StockLogDO getById(String stockLogId) {
        if (stockLogId == null || stockLogId.trim().isEmpty()) {
            return null;
        }
        return stockLogStatusMapper.selectByStockLogId(stockLogId.trim());
    }

    /**
     * 按用户编号和请求号读取已有流水，支撑入口预查和查单接口。
     *
     * @param userId 下单用户编号
     * @param requestId 客户端请求号
     * @return 流水记录，参数为空或找不到时返回 null
     */
    @Override
    public StockLogDO getByUserAndRequestId(Integer userId, String requestId) {
        if (userId == null || requestId == null || requestId.trim().isEmpty()) {
            return null;
        }
        return stockLogStatusMapper.selectByUserAndRequestId(userId, requestId.trim());
    }

    /**
     * 登记带请求号的初始流水；若并发命中唯一键冲突，则在事务外回查原记录。
     *
     * 本方法故意不声明 @Transactional：单条 INSERT 由数据库自动提交，捕获 DuplicateKeyException 后
     * 可直接回查原流水，不会触发 Spring 事务的 rollback-only 异常。
     *
     * @param userId 下单用户编号
     * @param requestId 客户端请求号
     * @param promoId 活动编号，null 规范化为 0
     * @param itemId 商品编号
     * @param amount 购买数量
     * @return 新建或冲突回查的流水结果
     */
    @Override
    public CreateResult createOrFind(Integer userId, String requestId, Integer promoId, Integer itemId, Integer amount) {
        String normalizedRequestId = requestId == null ? null : requestId.trim();
        int normalizedPromoId = promoId == null ? 0 : promoId;

        StockLogDO stockLog = new StockLogDO();
        stockLog.setStockLogId(UUID.randomUUID().toString().replace("-", ""));
        stockLog.setUserId(userId);
        stockLog.setRequestId(normalizedRequestId);
        stockLog.setPromoId(normalizedPromoId);
        stockLog.setItemId(itemId);
        stockLog.setAmount(amount);
        stockLog.setStatus(STATUS_PENDING);
        stockLog.setOrderId(null);

        try {
            stockLogStatusMapper.insertWithRequestId(stockLog);
            return CreateResult.created(stockLog);
        } catch (DuplicateKeyException e) {
            // 并发重试撞上 uk_user_request 唯一索引时，回查数据库里已经落库的那条权威记录。
            LOGGER.info("检测到同请求号并发冲突，回查已有流水，userId={}, requestId={}", userId, normalizedRequestId);
            StockLogDO existing = stockLogStatusMapper.selectByUserAndRequestId(userId, normalizedRequestId);
            if (existing == null) {
                throw e;
            }
            return CreateResult.existing(existing);
        }
    }

    /**
     * 在当前订单本地事务中将 status=1 条件更新为 status=2 并写入 orderId。
     *
     * 不开启独立事务，确保订单记录、销量、流水成功状态和 orderId 一起提交或一起回滚。
     *
     * @param stockLogId 库存流水编号
     * @param orderId 关联订单号
     * @return 是否实际更新了一行
     */
    @Override
    public boolean markCommittedIfPending(String stockLogId, String orderId) {
        if (stockLogId == null || stockLogId.trim().isEmpty() || orderId == null || orderId.trim().isEmpty()) {
            return false;
        }
        return stockLogStatusMapper.markCommittedIfPending(stockLogId.trim(), orderId.trim()) == 1;
    }

    /**
     * 在原始下单事务之外提交明确回滚状态。
     *
     * 条件更新只接受 status=1，保护已经提交的 status=2，也让重复失败回调保持幂等。
     * 返回 false 只表示本次没有完成 1 到 3 的实际更新，调用方仍可通过查询判断最终状态。
     *
     * @param stockLogId 库存流水编号
     * @param failCode 明确失败的业务码，其他回滚可为空
     * @return 是否实际更新了一行
     */
    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW, rollbackFor = Exception.class)
    public boolean markRollbackIfPending(String stockLogId, Integer failCode) {
        if (stockLogId == null || stockLogId.trim().isEmpty()) {
            return false;
        }
        return stockLogStatusMapper.markRollbackIfPending(stockLogId.trim(), failCode) == 1;
    }
}
