package com.imooc.miaoshaproject.dao;

import org.apache.ibatis.annotations.Param;

/**
 * 在订单本地事务中认领活动购买资格。
 * 数据库主键裁决同一用户在同一活动的并发下单。
 */
public interface PromoPurchaseMapper {
    int insert(@Param("promoId") Integer promoId, @Param("userId") Integer userId);
}
