package com.yesbee.nwtrack.notification;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "nwtrack.outbox.enabled", havingValue = "true", matchIfMissing = true)
public class OutboxPublisher {
    private final NotificationRetryWorker worker;

    public OutboxPublisher(NotificationRetryWorker worker) {
        this.worker = worker;
    }

    @Scheduled(fixedDelayString = "${nwtrack.outbox-delay:1000}")
    public void publish() {
        for (var queue : NotificationRetryWorker.Queue.values()) {
            for (var id : worker.due(queue)) worker.attempt(queue, id);
        }
    }
}
