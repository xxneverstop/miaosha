package com.imooc.miaoshaproject.service.impl;

import com.imooc.miaoshaproject.error.BusinessException;
import com.imooc.miaoshaproject.error.EmBusinessError;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.List;

/** Executes atomic preheat, admission and recoverable stock operations against the standalone Redis instance. */
@Service
public class StockReservation {
    private final StringRedisTemplate redis;
    private final boolean enabled;
    private final DefaultRedisScript<Long> reservation = script("stock-reservation.lua");
    private final DefaultRedisScript<Long> publish = script("stock-publish.lua");
    private final DefaultRedisScript<Long> token = script("stock-token.lua");

    public enum Warmup { INITIALIZED, EXISTING, REVIEW }

    public StockReservation(StringRedisTemplate redis, @Value("${miaosha.stock-mode:lua}") String stockMode,
                            @Value("${miaosha.mq-async-sync:true}") boolean async) {
        this.redis = redis;
        this.enabled = "lua".equals(stockMode) && async;
    }

    public boolean supports(int itemId, int amount) {
        return enabled && itemId > 0 && amount >= 1 && amount <= 99;
    }

    public Warmup publish(int itemId, int promoId, int initialStock) {
        Long result = redis.execute(publish, promoKeys(itemId, promoId), String.valueOf(promoId), String.valueOf(initialStock));
        if (Long.valueOf(1).equals(result)) return Warmup.INITIALIZED;
        if (Long.valueOf(0).equals(result)) return Warmup.EXISTING;
        return Warmup.REVIEW;
    }

    public boolean takeTokenSlot(int itemId, int promoId) {
        return Long.valueOf(1).equals(redis.execute(token, promoKeys(itemId, promoId), String.valueOf(promoId)));
    }

    public void reserve(String stockLogId, int itemId, int amount, Integer promoId) throws BusinessException {
        Long result = apply("reserve", stockLogId, itemId, amount, promoId);
        if (Long.valueOf(1).equals(result)) return;
        if (Long.valueOf(0).equals(result)) throw new BusinessException(EmBusinessError.STOCK_NOT_ENOUGH);
        if (Long.valueOf(-1).equals(result)) throw new BusinessException(EmBusinessError.UNKNOWN_ERROR, "下单请求已关闭");
        throw new IllegalStateException("Stock baseline needs review, code=" + result);
    }

    public void release(String stockLogId, int itemId, int amount, Integer promoId) {
        requireProof("release", stockLogId, itemId, amount, promoId);
    }

    public void verifyReservation(String stockLogId, int itemId, int amount, Integer promoId) {
        requireProof("check", stockLogId, itemId, amount, promoId);
    }

    private void requireProof(String operation, String stockLogId, int itemId, int amount, Integer promoId) {
        Long result = apply(operation, stockLogId, itemId, amount, promoId);
        if (!Long.valueOf(1).equals(result)) {
            throw new IllegalStateException("Stock baseline or reservation needs review, code=" + result);
        }
    }

    private Long apply(String operation, String stockLogId, int itemId, int amount, Integer promoId) {
        List<String> keys = stockKeys(itemId, "promo_stock_reservation_" + stockLogId);
        return redis.execute(reservation, keys, operation, String.valueOf(itemId), String.valueOf(amount),
                promoId == null ? "" : promoId.toString());
    }

    private List<String> promoKeys(int itemId, int promoId) {
        return stockKeys(itemId, "promo_door_count_" + promoId);
    }

    private List<String> stockKeys(int itemId, String operationKey) {
        return Arrays.asList("promo_item_stock_" + itemId, "promo_item_stock_invalid_" + itemId,
                "promo_item_stock_baseline_" + itemId, operationKey, "promo_item_stock_review_" + itemId);
    }

    private static DefaultRedisScript<Long> script(String filename) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("redis/" + filename));
        script.setResultType(Long.class);
        return script;
    }
}
