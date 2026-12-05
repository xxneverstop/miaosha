package com.imooc.miaoshaproject.service.impl;

import com.imooc.miaoshaproject.dao.StockLogDOMapper;
import com.imooc.miaoshaproject.dataobject.StockLogDO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Claims requests in the primary database and closes pending logs after the local order transaction has exited. */
@Service
public class StockLogService {
    private static final Logger LOGGER = LoggerFactory.getLogger(StockLogService.class);
    private final StockLogDOMapper mapper;
    private final StockReservation reservations;

    public StockLogService(StockLogDOMapper mapper, StockReservation reservations) {
        this.mapper = mapper;
        this.reservations = reservations;
    }

    // Returning through the proxy confirms the claim was committed before any half message is sent.
    @Transactional
    public void claim(StockLogDO log) {
        log.setRecoveryEligible(reservations.supports(log.getItemId(), log.getAmount()));
        if (mapper.claimRequest(log) != 1) {
            throw new IllegalStateException("Stock log claim affected an unexpected number of rows");
        }
    }

    public StockLogDO find(int userId, String requestId) {
        return mapper.selectByRequest(userId, requestId);
    }

    public StockLogDO read(String stockLogId) {
        return mapper.selectByPrimaryKey(stockLogId);
    }

    public StockLogDO closeAndRead(String stockLogId) {
        try {
            if (mapper.closePending(stockLogId) == 1) {
                StockLogDO closed = new StockLogDO();
                closed.setStockLogId(stockLogId);
                closed.setStatus(StockLogDO.FAILED);
                return closed;
            }
        } catch (RuntimeException e) {
            LOGGER.warn("Stock log close result uncertain, stockLogId={}", stockLogId, e);
        }
        return read(stockLogId);
    }
}
