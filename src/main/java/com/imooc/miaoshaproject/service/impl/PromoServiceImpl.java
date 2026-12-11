package com.imooc.miaoshaproject.service.impl;

import com.imooc.miaoshaproject.dao.PromoDOMapper;
import com.imooc.miaoshaproject.dataobject.PromoDO;
import com.imooc.miaoshaproject.error.BusinessException;
import com.imooc.miaoshaproject.error.EmBusinessError;
import com.imooc.miaoshaproject.service.ItemService;
import com.imooc.miaoshaproject.service.PromoService;
import com.imooc.miaoshaproject.service.UserService;
import com.imooc.miaoshaproject.service.model.ItemModel;
import com.imooc.miaoshaproject.service.model.PromoModel;
import com.imooc.miaoshaproject.service.model.UserModel;
import org.joda.time.DateTime;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Created by hzllb on 2018/11/18.
 */
@Service
public class PromoServiceImpl implements PromoService {
    // 检查并初始化全部发布键。任何残留键都不能被当作可重置的空库存。
    private static final String PUBLISH_LUA =
            "local marker=redis.call('GET',KEYS[1]) " +
            "local stock=redis.call('GET',KEYS[2]) " +
            "local door=redis.call('GET',KEYS[3]) " +
            "local sold=redis.call('EXISTS',KEYS[4]) " +
            "if marker and stock and door and tonumber(marker)==tonumber(ARGV[1]) then return 1 end " +
            "if marker or stock or door or sold==1 then return -1 end " +
            "redis.call('SET',KEYS[1],ARGV[1]) " +
            "redis.call('SET',KEYS[2],ARGV[2]) " +
            "redis.call('SET',KEYS[3],ARGV[3]) " +
            "return 0";

    private static final DefaultRedisScript<Long> PUBLISH_SCRIPT = new DefaultRedisScript<>(PUBLISH_LUA, Long.class);

    @Autowired
    private PromoDOMapper promoDOMapper;

    @Autowired
    private ItemService itemService;

    @Autowired
    private RedisTemplate redisTemplate;

    @Autowired
    private UserService userService;


    @Override
    public String generateSecondKillToken(Integer promoId, Integer itemId, Integer userId) {
        // 第1步：判断是否库存已售罄
        if (redisTemplate.hasKey("promo_item_stock_invalid_" + itemId)) {
            return null;
        }

        // 第2步：校验活动是否存在
        PromoDO promoDO = promoDOMapper.selectByPrimaryKey(promoId);
        PromoModel promoModel = convertFromDataObject(promoDO);
        if (promoModel == null) {
            return null;
        }

        // 活动和商品必须对应；结束瞬间起不再发令牌。
        if (!itemId.equals(promoModel.getItemId())) {
            return null;
        }
        promoModel.setStatus(statusAt(promoModel, DateTime.now()));
        // 只有进行中的活动才发放令牌
        if (promoModel.getStatus().intValue() != 2) {
            return null;
        }

        // 第4步：校验商品和用户是否存在
        ItemModel itemModel = itemService.getItemByIdInCache(itemId);
        if (itemModel == null) {
            return null;
        }
        UserModel userModel = userService.getUserByIdInCache(userId);
        if (userModel == null) {
            return null;
        }

        // 第5步：秒杀大闸计数 -1（详见"秒杀大闸"章节）
        long result = redisTemplate.opsForValue().increment("promo_door_count_" + promoId, -1);
        if (result < 0) {
            return null;
        }

        // 第6步：生成 token 并存入 Redis（5分钟有效期）
        String token = UUID.randomUUID().toString().replace("-", "");
        redisTemplate.opsForValue().set(
                "promo_token_" + promoId + "_userid_" + userId + "_itemid_" + itemId, token);
        redisTemplate.expire(
                "promo_token_" + promoId + "_userid_" + userId + "_itemid_" + itemId, 30, TimeUnit.MINUTES);

        return token;
    }

    @Override
    public PromoModel getPromoByItemId(Integer itemId) {
        //获取对应商品的秒杀活动信息
        PromoDO promoDO = promoDOMapper.selectByItemId(itemId);

        //dataobject->model
        PromoModel promoModel = convertFromDataObject(promoDO);
        if(promoModel == null){
            return null;
        }

        //判断当前时间是否秒杀活动即将开始或正在进行
        promoModel.setStatus(statusAt(promoModel, DateTime.now()));
        return promoModel;
    }

    @Override
    // 只读取 MySQL 的首发基线；是否能写入由 Redis 脚本在同一次操作中裁决。
    public String publishPromo(Integer promoId) throws BusinessException {
        PromoDO promoDO = promoDOMapper.selectByPrimaryKey(promoId);
        if (promoDO == null || promoDO.getItemId() == null || promoDO.getStartDate() == null
                || promoDO.getEndDate() == null || !new DateTime(promoDO.getStartDate()).isAfterNow()) {
            throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "活动不存在或已开始");
        }
        ItemModel itemModel = itemService.getItemById(promoDO.getItemId());
        if (itemModel == null || itemModel.getStock() == null || itemModel.getStock() < 0) {
            throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "活动商品或库存无效");
        }
        Long result = (Long) redisTemplate.execute(PUBLISH_SCRIPT, Arrays.asList(
                "promo_published_" + promoId, "promo_item_stock_" + itemModel.getId(),
                "promo_door_count_" + promoId, "promo_item_stock_invalid_" + itemModel.getId()),
                itemModel.getId(), itemModel.getStock(), (long) itemModel.getStock() * 5);
        if (result == null || result < 0) {
            throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "活动库存存在冲突，请先核对");
        }
        return result == 0 ? "published" : "already-published";
    }

    private int statusAt(PromoModel promoModel, DateTime now) {
        if (promoModel.getStartDate() == null || promoModel.getEndDate() == null) return 3;
        if (promoModel.getStartDate().isAfter(now)) return 1;
        return promoModel.getEndDate().isAfter(now) ? 2 : 3;
    }

    private PromoModel convertFromDataObject(PromoDO promoDO){
        if(promoDO == null){
            return null;
        }
        PromoModel promoModel = new PromoModel();
        BeanUtils.copyProperties(promoDO,promoModel);
        promoModel.setPromoItemPrice(new BigDecimal(promoDO.getPromoItemPrice()));
        promoModel.setStartDate(new DateTime(promoDO.getStartDate()));
        promoModel.setEndDate(new DateTime(promoDO.getEndDate()));
        return promoModel;
    }
}
