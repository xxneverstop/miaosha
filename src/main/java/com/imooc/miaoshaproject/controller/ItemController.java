package com.imooc.miaoshaproject.controller;

import com.imooc.miaoshaproject.controller.viewobject.ItemVO;
import com.imooc.miaoshaproject.error.BusinessException;
import com.imooc.miaoshaproject.error.EmBusinessError;
import com.imooc.miaoshaproject.response.CommonReturnType;
import com.imooc.miaoshaproject.service.CacheService;
import com.imooc.miaoshaproject.service.ItemService;
import com.imooc.miaoshaproject.service.PromoService;
import com.imooc.miaoshaproject.service.model.ItemModel;
import org.joda.time.format.DateTimeFormat;
import org.joda.time.DateTime;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;
import javax.servlet.http.HttpServletRequest;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Created by hzllb on 2018/11/18.
 */
@Controller("/item")
@RequestMapping("/item")
@CrossOrigin(origins = {"*"},allowCredentials = "true")
public class ItemController extends BaseController {
    private static final long MISSING_ITEM_TTL_SECONDS = 30L;

    @Autowired
    private ItemService itemService;

    @Autowired
    private RedisTemplate redisTemplate;
    @Autowired
    private CacheService cacheService;
    @Autowired
    private PromoService promoService;

    @Autowired
    private HttpServletRequest httpServletRequest;

    @Value("${miaosha.cache-mode:multi-level}")
    private String cacheMode;

    @Value("${miaosha.promo-publish-token:}")
    private String promoPublishToken;


    /** 发布入口先验口令；服务层负责开售时间和 Redis 状态的最终裁决。 */
    @RequestMapping(value = "/publishpromo", method = {RequestMethod.POST})
    @ResponseBody
    public CommonReturnType publishpromo(@RequestParam(name = "id") Integer id,
                                         @RequestHeader(value = "X-Promo-Publish-Token", required = false) String token)
            throws BusinessException {
        // 未配置口令时关闭发布入口，避免公开接口重置秒杀库存。
        if (promoPublishToken == null || promoPublishToken.isEmpty() || token == null
                || !MessageDigest.isEqual(promoPublishToken.getBytes(StandardCharsets.UTF_8),
                        token.getBytes(StandardCharsets.UTF_8))) {
            throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "活动发布未授权");
        }
        return CommonReturnType.create(promoService.publishPromo(id));
    }

    //创建商品的controller
    @RequestMapping(value = "/create",method = {RequestMethod.POST},consumes={CONTENT_TYPE_FORMED})
    @ResponseBody
    public CommonReturnType createItem(@RequestParam(name = "title")String title,
                                       @RequestParam(name = "description")String description,
                                       @RequestParam(name = "price")BigDecimal price,
                                       @RequestParam(name = "stock")Integer stock,
                                       @RequestParam(name = "imgUrl")String imgUrl) throws BusinessException {
        //封装service请求用来创建商品
        ItemModel itemModel = new ItemModel();
        itemModel.setTitle(title);
        itemModel.setDescription(description);
        itemModel.setPrice(price);
        itemModel.setStock(stock);
        itemModel.setImgUrl(imgUrl);

        ItemModel itemModelForReturn = itemService.createItem(itemModel);
        ItemVO itemVO = convertVOFromModel(itemModelForReturn);

        return CommonReturnType.create(itemVO);
    }

    //商品详情页浏览
    @RequestMapping(value = "/get",method = {RequestMethod.GET})
    @ResponseBody
    public CommonReturnType getItem(@RequestParam(name = "id")Integer id) throws BusinessException {
        ItemModel itemModel;

        switch (cacheMode) {
            case "none":
                // 无缓存：直接查 MySQL
                itemModel = itemService.getItemById(id);
                break;

            case "redis-only":
                // 仅 Redis 缓存
                itemModel = (ItemModel) redisTemplate.opsForValue().get("item_" + id);
                if (itemModel == null) {
                    itemModel = loadItemOrMarkMissing(id, "item_" + id);
                }
                break;

            case "multi-level":
            default:
                // 多级缓存（Caffeine → Redis → MySQL）
                // 同一 JVM 的同一商品只加载一次；其他商品不受这把按 Key 的本地互斥影响。
                itemModel = (ItemModel) cacheService.getOrLoad("item_" + id, key -> {
                    ItemModel loaded = (ItemModel) redisTemplate.opsForValue().get(key);
                    if (loaded == null) {
                        loaded = loadItemOrMarkMissing(id, key);
                    }
                    return loaded;
                });
                break;
        }

        if (itemModel == null) {
            throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "商品不存在");
        }
        ItemVO itemVO = convertVOFromModel(itemModel);
        if (itemVO.getPromoStatus() == 2) {
            // 活动期间返回 Redis 可售数，不回写缓存的商品快照。
            Object stock = redisTemplate.opsForValue().get("promo_item_stock_" + id);
            itemVO.setStock(stock == null ? null : ((Number) stock).intValue());
        }
        if (!"none".equals(cacheMode)) {
            // 商品资料仍可长缓存；销量按短 TTL 从已提交的 MySQL 状态加载。
            Integer sales = cacheService.getOrLoadSales("sales_" + id,
                    key -> itemService.getSalesByItemId(id));
            if (sales == null) {
                throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "商品不存在");
            }
            itemVO.setSales(sales);
        }
        return CommonReturnType.create(itemVO);
    }

    /** 只在商品快照未命中时查短时标记；数据库异常不会被误记为“商品不存在”。 */
    private ItemModel loadItemOrMarkMissing(Integer id, String itemKey) {
        String missingKey = "item_missing_" + id;
        if (Boolean.TRUE.equals(redisTemplate.hasKey(missingKey))) {
            return null;
        }
        ItemModel loaded = itemService.getItemById(id);
        if (loaded == null) {
            redisTemplate.opsForValue().set(missingKey, "true", MISSING_ITEM_TTL_SECONDS, TimeUnit.SECONDS);
        } else {
            redisTemplate.opsForValue().set(itemKey, loaded, 30, TimeUnit.MINUTES);
        }
        return loaded;
    }

    //商品列表页面浏览
    @RequestMapping(value = "/list",method = {RequestMethod.GET})
    @ResponseBody
    public CommonReturnType listItem(){
        List<ItemModel> itemModelList = itemService.listItem();

        //使用stream apiJ将list内的itemModel转化为ITEMVO;
        List<ItemVO> itemVOList =  itemModelList.stream().map(itemModel -> {
            ItemVO itemVO = this.convertVOFromModel(itemModel);
            return itemVO;
        }).collect(Collectors.toList());
        return CommonReturnType.create(itemVOList);
    }



    private ItemVO convertVOFromModel(ItemModel itemModel){
        if(itemModel == null){
            return null;
        }
        ItemVO itemVO = new ItemVO();
        BeanUtils.copyProperties(itemModel,itemVO);
        if(itemModel.getPromoModel() != null){
            // 缓存中的活动状态会过期，响应按当前时间重算。
            DateTime now = DateTime.now();
            if (itemModel.getPromoModel().getStartDate() != null
                    && itemModel.getPromoModel().getEndDate() != null
                    && itemModel.getPromoModel().getEndDate().isAfter(now)) {
                itemVO.setPromoStatus(itemModel.getPromoModel().getStartDate().isAfter(now) ? 1 : 2);
                itemVO.setPromoId(itemModel.getPromoModel().getId());
                itemVO.setStartDate(itemModel.getPromoModel().getStartDate().toString(DateTimeFormat.forPattern("yyyy-MM-dd HH:mm:ss")));
                itemVO.setEndDate(itemModel.getPromoModel().getEndDate().toString(DateTimeFormat.forPattern("yyyy-MM-dd HH:mm:ss")));
                itemVO.setPromoPrice(itemModel.getPromoModel().getPromoItemPrice());
            } else {
                itemVO.setPromoStatus(0);
            }
        }else{
            itemVO.setPromoStatus(0);
        }
        return itemVO;
    }



}
