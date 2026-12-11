package com.imooc.miaoshaproject.service.impl;

import com.imooc.miaoshaproject.dao.ItemStockDOMapper;
import com.imooc.miaoshaproject.dao.OrderDOMapper;
import com.imooc.miaoshaproject.dao.PromoPurchaseMapper;
import com.imooc.miaoshaproject.dao.SequenceDOMapper;
import com.imooc.miaoshaproject.dao.StockLogDOMapper;
import com.imooc.miaoshaproject.dao.UserDOMapper;
import com.imooc.miaoshaproject.dataobject.OrderDO;
import com.imooc.miaoshaproject.dataobject.SequenceDO;
import com.imooc.miaoshaproject.dataobject.StockLogDO;
import com.imooc.miaoshaproject.error.BusinessException;
import com.imooc.miaoshaproject.error.EmBusinessError;
import com.imooc.miaoshaproject.service.ItemService;
import com.imooc.miaoshaproject.service.OrderService;
import com.imooc.miaoshaproject.service.StockLogService;
import com.imooc.miaoshaproject.service.UserService;
import com.imooc.miaoshaproject.service.model.ItemModel;
import com.imooc.miaoshaproject.service.model.OrderModel;
import com.imooc.miaoshaproject.service.model.UserModel;
import lombok.extern.slf4j.Slf4j;
import org.joda.time.DateTime;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationAdapter;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 创建订单并协调 Redis 预扣、MySQL 本地事务和库存流水状态。
 *
 * 原始事务负责订单、销量和成功流水状态。事务完成回调负责在明确回滚后启动 Redis
 * 回补，并通过独立的 StockLogService 事务提交 status=3。
 */
@Slf4j
@Service
public class OrderServiceImpl implements OrderService {

    @Autowired
    private SequenceDOMapper sequenceDOMapper;

    @Autowired
    private ItemService itemService;

    @Autowired
    private UserService userService;

    @Autowired
    private OrderDOMapper orderDOMapper;

    @Autowired
    private PromoPurchaseMapper promoPurchaseMapper;

    @Autowired
    private RedisTemplate redisTemplate;

    @Autowired
    private StockLogDOMapper stockLogDOMapper;

    @Autowired
    private StockLogService stockLogService;

    @Autowired
    private ItemStockDOMapper itemStockDOMapper;

    @Value("${miaosha.mq-async-sync:true}")
    private boolean mqAsyncSync;


    /**
     * 创建订单并在原始数据库事务中写入订单、销量和 status=2。
     *
     * Redis 预扣成功后注册回补回调。明确回滚时，流水状态由 afterCompletion 调用独立事务服务写为 3。
     *
     * @param userId 用户编号
     * @param itemId 商品编号
     * @param promoId 活动编号，可为空
     * @param amount 购买数量
     * @param stockLogId 发送半消息前创建的库存流水编号
     * @return 创建成功的订单模型
     * @throws BusinessException 参数校验、库存不足或订单写入业务异常
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public OrderModel createOrder(Integer userId, Integer itemId, Integer promoId, Integer amount, String stockLogId) throws BusinessException {
        final AtomicReference<Integer> failCode = new AtomicReference<>();
        // stock_log 在发送半消息前已经创建为 status=1。先注册状态回调，保证校验失败和运行时异常也能记录明确回滚。
        if (stockLogId != null) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronizationAdapter() {
                        @Override
                        public void afterCompletion(int status) {
                            if (status == TransactionSynchronization.STATUS_ROLLED_BACK) {
                                try {
                                    // 原始订单事务已经结束，status=3 必须通过独立事务提交。
                                    stockLogService.markRollbackIfPending(stockLogId, failCode.get());
                                } catch (Exception e) {
                                    // 写入失败时保留 status=1，让 Broker 继续回查，不猜测最终结果。
                                    log.error("库存流水回滚状态写入失败，stockLogId={}", stockLogId, e);
                                }
                            }
                        }
                    });
        }

        //1.校验下单状态,下单的商品是否存在，用户是否合法，购买数量是否正确
        //    ItemModel itemModel = itemService.getItemById(itemId);
            ItemModel itemModel = itemService.getItemByIdInCache(itemId);
            if(itemModel == null){
                throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR,"商品信息不存在");
            }

            UserModel userModel = userService.getUserByIdInCache(userId);
            if(userModel == null){
                throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR,"用户信息不存在");
        }
        if(amount <= 0 || amount > 99){
            throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR,"数量信息不正确");
        }

        //校验活动信息
        if(promoId != null){
            //（1）校验对应活动是否存在这个适用商品
            if(itemModel.getPromoModel() == null || itemModel.getPromoModel().getId() == null
                    || !promoId.equals(itemModel.getPromoModel().getId())){
                throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR,"活动信息不正确");
            }
            // 缓存中的 status 只是生成快照时的状态，下单必须按此刻的起止时间裁决。
            DateTime now = DateTime.now();
            if(itemModel.getPromoModel().getStartDate() == null || itemModel.getPromoModel().getEndDate() == null
                    || itemModel.getPromoModel().getStartDate().isAfter(now)
                    || !itemModel.getPromoModel().getEndDate().isAfter(now)) {
                throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR,"活动未开始或已结束");
            }
        }

        if (promoId != null) {
            // 先在订单事务内认领资格，再扣 Redis；重复购买不能触发库存预扣和回补。
            try {
                if (promoPurchaseMapper.insert(promoId, userId) != 1) {
                    throw new BusinessException(EmBusinessError.UNKNOWN_ERROR, "购买资格写入失败");
                }
            } catch (DuplicateKeyException e) {
                failCode.set(EmBusinessError.PROMO_ALREADY_PURCHASED.getErrCode());
                throw new BusinessException(EmBusinessError.PROMO_ALREADY_PURCHASED);
            }
        }

        //2.落单减redis库存
        boolean result = itemService.decreaseStock(itemId,amount);
        if(!result){
            throw new BusinessException(EmBusinessError.STOCK_NOT_ENOUGH);
        }

        // 当前 Lua 模式已预扣 Redis 库存，须在后续写库前登记回调，处理数据库回滚后的补偿。
        // 此处只登记回调，不会立即回补；MySQL 事务不会自动撤销 Redis 的修改。
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronizationAdapter() {
                    @Override
                    // Spring 在本次数据库事务提交或回滚完成后调用；本链路仍由当前下单线程执行。
                    public void afterCompletion(int status) {
                        // status 是 Spring 的事务完成状态，与 stock_log.status 不同；仅明确回滚时回补。
                        if (status == TransactionSynchronization.STATUS_ROLLED_BACK) {
                            // 最多尝试 3 次（含首次），成功后立即退出。
                            for (int i = 0; i < 3; i++) {
                                try {
                                    itemService.increaseStock(itemId, amount);
                                    return;   // 成功，退出
                                } catch (Exception e) {
                                    if (i < 2) {
                                        try {
                                            Thread.sleep(100L * (i + 1));
                                        } catch (InterruptedException ignored) {
                                        }
                                    } else {
                                        // 3 次都失败只记录日志，保留 stockLogId 供后续核查；当前没有自动对账。
                                        log.error("Redis回补失败！itemId={}, amount={}, stockLogId={}",
                                                itemId, amount, stockLogId, e);
                                    }
                                }
                            }
                        }
                    }
                });




        //3.订单入库
        OrderModel orderModel = new OrderModel();
        orderModel.setUserId(userId);
        orderModel.setItemId(itemId);
        orderModel.setAmount(amount);
        if(promoId != null){
            orderModel.setItemPrice(itemModel.getPromoModel().getPromoItemPrice());
        }else{
            orderModel.setItemPrice(itemModel.getPrice());
        }
        orderModel.setPromoId(promoId);
        orderModel.setOrderPrice(orderModel.getItemPrice().multiply(new BigDecimal(amount)));

        //生成交易流水号,订单号
        orderModel.setId(generateOrderNo());
        OrderDO orderDO = convertFromOrderModel(orderModel);
        // 写入订单
        orderDOMapper.insertSelective(orderDO);

        // 写入销量
        itemService.increaseSales(itemId,amount);

        // 在同一订单事务内条件更新流水状态为成功并绑定订单号，防止已回滚流水被误覆盖。
        if (!stockLogService.markCommittedIfPending(stockLogId, orderModel.getId())) {
            throw new BusinessException(EmBusinessError.UNKNOWN_ERROR, "库存流水状态更新失败");
        }

        //// 临时故障注入：验证写入后发生业务异常时能否回滚，实验结束后删除
        //if (itemId == 6 && amount == 1) {
        //    System.out.println("STEP2_REPRO orderId=" + orderModel.getId()
        //            + ", stockLogId=" + stockLogId);
        //    throw new BusinessException(EmBusinessError.UNKNOWN_ERROR);
        //}

        // mq-async-sync=false 时：同步更新 MySQL 库存（不经过 MQ），方便压测对比
        if (!mqAsyncSync) {
            itemStockDOMapper.decreaseStock(itemId, amount);
        }

        //// 在订单入库后、返回前端前，恢复事务后异步更新库存的逻辑
        //TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronizationAdapter() {
        //    @Override
        //    public void afterCommit() {
        //        // 事务提交成功后，异步更新数据库库存
        //        boolean mqResult = itemService.asyncDecreaseStock(itemId, amount);
        //    }
        //});

        //4.返回前端
        return orderModel;
    }


    /**
     * 生成订单号并更新订单序列。
     *
     * @return 订单号
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    private String generateOrderNo(){
        //订单号有16位
        StringBuilder stringBuilder = new StringBuilder();
        //前8位为时间信息，年月日
        LocalDateTime now = LocalDateTime.now();
        String nowDate = now.format(DateTimeFormatter.ISO_DATE).replace("-","");
        stringBuilder.append(nowDate);

        //中间6位为自增序列
        //获取当前sequence
        int sequence = 0;
        SequenceDO sequenceDO =  sequenceDOMapper.getSequenceByName("order_info");
        sequence = sequenceDO.getCurrentValue();
        sequenceDO.setCurrentValue(sequenceDO.getCurrentValue() + sequenceDO.getStep());
        sequenceDOMapper.updateByPrimaryKeySelective(sequenceDO);
        String sequenceStr = String.valueOf(sequence);
        for(int i = 0; i < 6-sequenceStr.length();i++){
            stringBuilder.append(0);
        }
        stringBuilder.append(sequenceStr);


        //最后2位为分库分表位,暂时写死
        stringBuilder.append("00");

        return stringBuilder.toString();
    }
    /**
     * 将服务层订单模型转换为数据库订单对象。
     *
     * @param orderModel 服务层订单模型
     * @return 数据库订单对象，输入为空时返回 null
     */
    private OrderDO convertFromOrderModel(OrderModel orderModel){
        if(orderModel == null){
            return null;
        }
        OrderDO orderDO = new OrderDO();
        BeanUtils.copyProperties(orderModel,orderDO);
        orderDO.setItemPrice(orderModel.getItemPrice().doubleValue());
        orderDO.setOrderPrice(orderModel.getOrderPrice().doubleValue());
        return orderDO;
    }
}
