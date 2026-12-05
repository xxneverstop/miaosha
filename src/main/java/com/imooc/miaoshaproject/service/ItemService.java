package com.imooc.miaoshaproject.service;

import com.imooc.miaoshaproject.error.BusinessException;
import com.imooc.miaoshaproject.service.model.ItemModel;

import java.util.List;

/** Item operations and stock mutations used by local ordering and promo entry points. */
public interface ItemService {
    // 库存回补（Redis 扣减失败时，把扣掉的加回去）
    boolean increaseStock(Integer itemId, Integer amount) throws BusinessException;

    // 异步更新库存（发 MQ 消息，让消费者去更新数据库）
    boolean asyncDecreaseStock(Integer itemId, Integer amount);

    // 缓存模型
    ItemModel getItemByIdInCache(Integer id);

    //创建商品
    ItemModel createItem(ItemModel itemModel) throws BusinessException;

    //商品列表浏览
    List<ItemModel> listItem();

    //商品详情浏览
    ItemModel getItemById(Integer id);

    //库存扣减
    boolean decreaseStock(Integer itemId,Integer amount)throws BusinessException;

    //商品销量增加
    void increaseSales(Integer itemId,Integer amount)throws BusinessException;

}
