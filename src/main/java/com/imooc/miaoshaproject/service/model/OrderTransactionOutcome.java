package com.imooc.miaoshaproject.service.model;

import org.springframework.transaction.support.TransactionSynchronization;

/** Carries same-thread evidence from the order transaction to its caller after JDBC cleanup. */
public final class OrderTransactionOutcome {
    private int completion = TransactionSynchronization.STATUS_UNKNOWN;
    private boolean redisDeducted;

    public void completed(int status) {
        completion = status;
    }

    public void redisDeducted() {
        redisDeducted = true;
    }

    public boolean isCommitted() {
        return completion == TransactionSynchronization.STATUS_COMMITTED;
    }

    public boolean isRolledBack() {
        return completion == TransactionSynchronization.STATUS_ROLLED_BACK;
    }

    public boolean wasRedisDeducted() {
        return redisDeducted;
    }
}
