package com.imooc.miaoshaproject.dao;

import com.imooc.miaoshaproject.dataobject.StockLogDO;
import org.apache.ibatis.annotations.Param;

/**
 * 负责库存流水的请求幂等查询、建单登记与状态条件更新。
 *
 * 该接口只承载手工维护的 SQL，避免修改 MyBatis Generator 生成的 StockLogDOMapper，
 * 防止后续重新生成代码时覆盖幂等约束和状态机保护逻辑。
 */
public interface StockLogStatusMapper {

    /**
     * 按流水编号读取包含请求号和订单号的完整流水记录。
     *
     * @param stockLogId 库存流水编号
     * @return 流水记录，不存在时返回 null
     */
    StockLogDO selectByStockLogId(@Param("stockLogId") String stockLogId);

    /**
     * 按用户编号和请求号查询已有流水，用于入口幂等预查、并发冲突回查和查单接口。
     *
     * @param userId 下单用户编号
     * @param requestId 客户端请求号
     * @return 流水记录，不存在时返回 null
     */
    StockLogDO selectByUserAndRequestId(@Param("userId") Integer userId,
                                        @Param("requestId") String requestId);

    /**
     * 登记带请求号的初始库存流水（status=1），由 (user_id, request_id) 唯一索引兜底并发。
     *
     * @param stockLog 待写入的初始流水记录
     * @return 插入行数
     */
    int insertWithRequestId(StockLogDO stockLog);

    /**
     * 在订单本地事务内将处理中流水从 status=1 条件更新为 status=2，并原子绑定订单号。
     *
     * @param stockLogId 库存流水编号
     * @param orderId 提交的订单号
     * @return 实际更新的行数，正常提交必须为 1
     */
    int markCommittedIfPending(@Param("stockLogId") String stockLogId,
                               @Param("orderId") String orderId);

    /**
     * 仅把仍处于处理中状态的流水标记为明确回滚。
     *
     * @param stockLogId 库存流水编号
     * @param failCode 明确失败的业务码，其他回滚可为空
     * @return 实际从 status=1 更新为 status=3 的行数
     */
    int markRollbackIfPending(@Param("stockLogId") String stockLogId,
                              @Param("failCode") Integer failCode);
}
