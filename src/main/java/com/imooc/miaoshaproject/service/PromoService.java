package com.imooc.miaoshaproject.service;

import com.imooc.miaoshaproject.service.model.PromoModel;
import com.imooc.miaoshaproject.error.BusinessException;

/**
 * Created by hzllb on 2018/11/18.
 */
public interface PromoService {
    // 新增这个方法（在 interface 中添加）
    String generateSecondKillToken(Integer promoId, Integer itemId, Integer userId);

    //根据itemid获取即将进行的或正在进行的秒杀活动
    PromoModel getPromoByItemId(Integer itemId);

    /**
     * 开售前原子预热活动库存、大闸和发布标记。
     *
     * @return 首发为 published，完整重复发布为 already-published
     * @throws BusinessException 活动无效、已开售或 Redis 键存在冲突
     */
    String publishPromo(Integer promoId) throws BusinessException;
}
