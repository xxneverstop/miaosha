package com.imooc.miaoshaproject.service.impl;

import com.imooc.miaoshaproject.dao.OrderDOMapper;
import com.imooc.miaoshaproject.dao.StockLogDOMapper;
import com.imooc.miaoshaproject.dataobject.OrderDO;
import com.imooc.miaoshaproject.dataobject.StockLogDO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

/** Closes stale requests and reconciles eligible logs using independent per-row database/Redis operations. */
@Service
public class StockRecoveryService {
    private static final Logger LOGGER = LoggerFactory.getLogger(StockRecoveryService.class);
    private static final int BATCH_SIZE = 100;
    private final StockLogDOMapper logs;
    private final OrderDOMapper orders;
    private final StockReservation reservations;
    private final StockConsumeService consumer;

    public StockRecoveryService(StockLogDOMapper logs, OrderDOMapper orders, StockReservation reservations,
                                StockConsumeService consumer) {
        this.logs = logs;
        this.orders = orders;
        this.reservations = reservations;
        this.consumer = consumer;
    }

    public void runOnce(int closeAfterSeconds, int syncAfterSeconds) {
        Timestamp upper = logs.databaseTime();
        Timestamp closeCutoff = logs.cutoff(upper, closeAfterSeconds);
        scan("close", closeCutoff, logs::expiring, StockLogDO::getCreatedAt, row -> close(row, closeCutoff));
        scan("release", upper, logs::unreleased, StockLogDO::getCreatedAt,
                row -> release(row.getStockLogId(), row.getItemId(), row.getAmount(), row.getPromoId()));
        Timestamp syncCutoff = logs.cutoff(upper, syncAfterSeconds);
        scan("consume", syncCutoff, logs::unsynced, StockLogDO::getCommittedAt, this::reconcileConsumption);
    }

    private void close(StockLogDO row, Timestamp cutoff) {
        String id = row.getStockLogId();
        boolean closed;
        try {
            closed = logs.closeExpired(id, cutoff) == 1;
        } catch (RuntimeException e) {
            // A lost commit response does not authorize release without a durable terminal decision.
            StockLogDO latest = logs.selectByPrimaryKey(id);
            if (latest == null || !Integer.valueOf(StockLogDO.FAILED).equals(latest.getStatus())) {
                throw e;
            }
            closed = true;
        }
        if (closed) {
            LOGGER.info("Expired order closed, stockLogId={}, automaticStockRecovery={}", id, row.isRecoveryEligible());
        }
    }

    public void release(String stockLogId, int itemId, int amount, Integer promoId) {
        reservations.release(stockLogId, itemId, amount, promoId);
        logs.markReleased(stockLogId);
    }

    private void reconcileConsumption(StockLogDO row) {
        OrderDO order = row.getOrderId() == null ? null : orders.selectByPrimaryKey(row.getOrderId());
        if (order == null || !Objects.equals(order.getUserId(), row.getUserId())
                || !Objects.equals(order.getItemId(), row.getItemId())
                || !Objects.equals(order.getAmount(), row.getAmount())
                || !Objects.equals(order.getPromoId(), row.getPromoId() == null ? Integer.valueOf(0) : row.getPromoId())) {
            throw new IllegalStateException("Order and stock log do not match");
        }
        reservations.verifyReservation(row.getStockLogId(), row.getItemId(), row.getAmount(), row.getPromoId());
        consumer.consumeOnce(row.getStockLogId(), row.getItemId(), row.getAmount());
        LOGGER.info("Stock consumption reconciled, stockLogId={}", row.getStockLogId());
    }

    private void scan(String step, Timestamp upper, Batch query, Function<StockLogDO, Timestamp> time,
                      Consumer<StockLogDO> action) {
        Timestamp after = null;
        String afterId = null;
        while (true) {
            List<StockLogDO> rows = query.select(upper, after, afterId, BATCH_SIZE);
            for (StockLogDO row : rows) {
                after = time.apply(row);
                afterId = row.getStockLogId();
                try {
                    action.accept(row);
                } catch (RuntimeException e) {
                    LOGGER.warn("Stock recovery review, step={}, stockLogId={}, itemId={}", step, afterId, row.getItemId(), e);
                }
            }
            if (rows.size() < BATCH_SIZE) return;
        }
    }

    private interface Batch {
        List<StockLogDO> select(Timestamp upper, Timestamp after, String afterId, int limit);
    }
}
