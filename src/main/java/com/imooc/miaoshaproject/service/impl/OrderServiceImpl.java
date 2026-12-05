package com.imooc.miaoshaproject.service.impl;

import com.imooc.miaoshaproject.dao.ItemStockDOMapper;
import com.imooc.miaoshaproject.dao.OrderDOMapper;
import com.imooc.miaoshaproject.dao.SequenceDOMapper;
import com.imooc.miaoshaproject.dao.StockLogDOMapper;
import com.imooc.miaoshaproject.dao.UserDOMapper;
import com.imooc.miaoshaproject.dataobject.OrderDO;
import com.imooc.miaoshaproject.dataobject.SequenceDO;
import com.imooc.miaoshaproject.error.BusinessException;
import com.imooc.miaoshaproject.error.EmBusinessError;
import com.imooc.miaoshaproject.service.ItemService;
import com.imooc.miaoshaproject.service.OrderService;
import com.imooc.miaoshaproject.service.UserService;
import com.imooc.miaoshaproject.service.model.ItemModel;
import com.imooc.miaoshaproject.service.model.OrderModel;
import com.imooc.miaoshaproject.service.model.OrderTransactionOutcome;
import com.imooc.miaoshaproject.service.model.UserModel;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationAdapter;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/** Validates purchases and atomically writes the order, sales and successful stock log in MySQL. */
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
    private StockLogDOMapper stockLogDOMapper;

    @Autowired
    private ItemStockDOMapper itemStockDOMapper;

    @Autowired
    private StockReservation reservations;

    @Value("${miaosha.mq-async-sync:true}")
    private boolean mqAsyncSync;

    @Value("${miaosha.stock-mode:lua}")
    private String stockMode;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public OrderModel createOrder(Integer userId, Integer itemId, Integer promoId, Integer amount,
                                  String stockLogId, OrderTransactionOutcome outcome) throws BusinessException {
        // The connection is still bound here. The caller writes the terminal failure after proxy cleanup.
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronizationAdapter() {
            @Override
            public void afterCompletion(int status) {
                outcome.completed(status);
            }
        });

        ItemModel item = itemService.getItemByIdInCache(itemId);
        if (item == null) {
            throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "商品信息不存在");
        }
        UserModel user = userService.getUserByIdInCache(userId);
        if (user == null) {
            throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "用户信息不存在");
        }
        if (amount <= 0 || amount > 99) {
            throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "数量信息不正确");
        }
        if (promoId != null && (item.getPromoModel() == null || !promoId.equals(item.getPromoModel().getId())
                || !Integer.valueOf(2).equals(item.getPromoModel().getStatus()))) {
            throw new BusinessException(EmBusinessError.PARAMETER_VALIDATION_ERROR, "活动不适用于该商品或不在有效期内");
        }

        if (reservations.supports(itemId, amount)) {
            reservations.reserve(stockLogId, itemId, amount, promoId);
        } else {
            if (!itemService.decreaseStock(itemId, amount)) {
                throw new BusinessException(EmBusinessError.STOCK_NOT_ENOUGH);
            }
            if (!"mysql".equals(stockMode)) {
                outcome.redisDeducted();
            }
        }

        OrderModel order = new OrderModel();
        order.setUserId(userId);
        order.setItemId(itemId);
        order.setAmount(amount);
        order.setPromoId(promoId);
        order.setItemPrice(promoId == null ? item.getPrice() : item.getPromoModel().getPromoItemPrice());
        order.setOrderPrice(order.getItemPrice().multiply(BigDecimal.valueOf(amount)));
        order.setId(generateOrderNo());
        if (orderDOMapper.insertSelective(convertFromOrderModel(order)) != 1) {
            throw new IllegalStateException("Order insert affected an unexpected number of rows");
        }
        itemService.increaseSales(itemId, amount);

        // A concurrent close can win while the transaction is in flight. Then none of the order writes may commit.
        if (stockLogDOMapper.commitPending(stockLogId, order.getId()) != 1) {
            throw new IllegalStateException("Stock log is no longer pending");
        }
        if (!mqAsyncSync && itemStockDOMapper.decreaseStock(itemId, amount) != 1) {
            throw new BusinessException(EmBusinessError.STOCK_NOT_ENOUGH);
        }
        return order;
    }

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
        if (sequenceDOMapper.updateByPrimaryKeySelective(sequenceDO) != 1) {
            throw new IllegalStateException("Order sequence update failed");
        }
        String sequenceStr = String.valueOf(sequence);
        for(int i = 0; i < 6-sequenceStr.length();i++){
            stringBuilder.append(0);
        }
        stringBuilder.append(sequenceStr);


        //最后2位为分库分表位,暂时写死
        stringBuilder.append("00");

        return stringBuilder.toString();
    }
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
