package com.starhub.marketing;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Test-only fault injection, all off unless set on the command line by the isolated acceptance
 * scripts (infra/test-v07.ps1, infra/test-v08.ps1). Never configured in application.yml defaults.
 * <ul>
 * <li>haltAfterPublish / haltAfterCommit: kill the JVM after the N-th publish (before XACK) or commit
 * (before the MQ ACK).</li>
 * <li>confirmLostEvery: every N-th confirmed publish is treated as if the confirm never arrived: the
 * stream entry stays pending and is published again (duplicate message).</li>
 * <li>ackLostEvery: every N-th committed claim drops its channel instead of acknowledging: the broker
 * redelivers a message whose transaction already committed.</li>
 * <li>holdBeforeCommitMs: the worker keeps a fetched message unacknowledged this long before applying
 * it (RabbitMQ ready=0 but unacked&gt;0).</li>
 * <li>failRedemption: the redemption row insert fails after the voucher was marked REDEEMED inside the
 * same transaction, which must roll back.</li>
 * </ul>
 */
@Component
public class Faults {
    final int haltAfterPublish;
    final int haltAfterCommit;
    final int confirmLostEvery;
    final int ackLostEvery;
    final long holdBeforeCommitMs;
    final boolean failRedemption;

    @org.springframework.beans.factory.annotation.Autowired
    Faults(Environment env) {
        this(env.getProperty("starhub.marketing.fault.halt-after-publish", Integer.class, 0),
                env.getProperty("starhub.marketing.fault.halt-after-commit", Integer.class, 0),
                env.getProperty("starhub.marketing.fault.confirm-lost-every", Integer.class, 0),
                env.getProperty("starhub.marketing.fault.ack-lost-every", Integer.class, 0),
                env.getProperty("starhub.marketing.fault.hold-before-commit-ms", Long.class, 0L),
                env.getProperty("starhub.marketing.fault.fail-redemption", Boolean.class, false));
    }

    Faults(int haltAfterPublish, int haltAfterCommit, int confirmLostEvery, int ackLostEvery,
           long holdBeforeCommitMs, boolean failRedemption) {
        this.haltAfterPublish = haltAfterPublish;
        this.haltAfterCommit = haltAfterCommit;
        this.confirmLostEvery = confirmLostEvery;
        this.ackLostEvery = ackLostEvery;
        this.holdBeforeCommitMs = holdBeforeCommitMs;
        this.failRedemption = failRedemption;
    }

    static Faults none() {
        return new Faults(0, 0, 0, 0, 0, false);
    }

    boolean any() {
        return haltAfterPublish > 0 || haltAfterCommit > 0 || confirmLostEvery > 0 || ackLostEvery > 0
                || holdBeforeCommitMs > 0 || failRedemption;
    }
}
