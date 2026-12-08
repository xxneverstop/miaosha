package com.imooc.miaoshaproject.dao;

import org.apache.ibatis.annotations.Param;

/**
 * 负责库存流水状态的条件更新。
 *
 * 该接口只承载手工维护的状态流转 SQL，避免修改 MyBatis Generator 生成的
 * StockLogDOMapper，防止后续重新生成代码时覆盖状态保护逻辑。
 */
public interface StockLogStatusMapper {

    /**
     * 仅把仍处于处理中状态的流水标记为明确回滚。
     *
     * @param stockLogId 库存流水编号
     * @return 实际从 status=1 更新为 status=3 的行数
     */
    int markRollbackIfPending(@Param("stockLogId") String stockLogId);
}
