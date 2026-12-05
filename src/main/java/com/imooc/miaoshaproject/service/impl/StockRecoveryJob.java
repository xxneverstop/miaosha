package com.imooc.miaoshaproject.service.impl;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Enables periodic order close and stock recovery only after the operator verifies the stock baseline. */
@Component
@EnableScheduling
@ConditionalOnProperty(name = "miaosha.stock-recovery.enabled", havingValue = "true")
public class StockRecoveryJob {
    private final StockRecoveryService recovery;
    private final int closeAfterSeconds;
    private final int syncAfterSeconds;

    public StockRecoveryJob(StockRecoveryService recovery,
                            @Value("${miaosha.stock-recovery.close-after-seconds}") int closeAfterSeconds,
                            @Value("${miaosha.stock-recovery.sync-after-seconds}") int syncAfterSeconds) {
        if (closeAfterSeconds <= 0 || syncAfterSeconds <= 0) {
            throw new IllegalArgumentException("Stock recovery timeouts must be positive");
        }
        this.recovery = recovery;
        this.closeAfterSeconds = closeAfterSeconds;
        this.syncAfterSeconds = syncAfterSeconds;
    }

    @Scheduled(fixedDelayString = "${miaosha.stock-recovery.interval-ms}")
    public void recover() {
        recovery.runOnce(closeAfterSeconds, syncAfterSeconds);
    }
}
