package io.paylab.gateway.outbox;

import io.paylab.gateway.repo.OutboxRepository;
import java.time.Instant;
import java.util.List;
import org.apache.seata.spring.annotation.GlobalLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * DB-polling relay (spec allows this for MVP). "Publishing" is a structured log line until a
 * broker exists; consumers (recon, portal feeds) arrive in Phase 3. At-least-once by design.
 */
@Component
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger("paylab.outbox");

    private final OutboxRepository outbox;

    public OutboxRelay(OutboxRepository outbox) {
        this.outbox = outbox;
    }

    /**
     * Polls up to 50 unpublished outbox rows every second, "publishes" each (a log line for
     * now), and marks the batch published with a single bulk UPDATE. Publish and mark share one
     * transaction, so a crash mid-batch re-delivers the whole batch on the next tick — consumers
     * must deduplicate.
     *
     * <p>{@code @GlobalLock} keeps the relay off rows of a Seata global transaction that has not
     * ended yet. Those are already committed locally, so without it the relay would publish an
     * event whose capture then rolls back, and stamping {@code published_at} would make Seata
     * refuse the undo ("dirty undo log"), leaving the payment CAPTURED for good. It waits up to
     * 40 x 50 ms for the transaction to end; past that the tick fails before publishing anything
     * and the next one tries again.
     */
    @GlobalLock(lockRetryInterval = 50, lockRetryTimes = 40)
    @Scheduled(fixedDelayString = "${paylab.outbox.poll-ms:1000}")
    @Transactional
    public void drain() {
        List<OutboxEvent> batch = outbox.findUnpublished(PageRequest.of(0, 50));
        if (batch.isEmpty()) {
            return;
        }
        for (OutboxEvent event : batch) {
            log.info(
                    "outbox-publish type={} aggregate={}/{} payload={}",
                    event.getEventType(),
                    event.getAggregateType(),
                    event.getAggregateId(),
                    event.getPayload());
        }
        outbox.markPublished(batch.stream().map(OutboxEvent::getId).toList(), Instant.now());
    }
}
