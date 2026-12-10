package io.paylab.gateway.outbox;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.paylab.gateway.repo.OutboxRepository;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.data.domain.PageRequest;

@DataJpaTest(properties = "spring.test.database.replace=NONE")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class OutboxRelayTest {

    @Autowired
    private OutboxRepository outbox;

    private OutboxEvent pending(String eventType) {
        return outbox.save(new OutboxEvent("payment", "pay_1", eventType, "{}", Instant.now()));
    }

    @Test
    void drainMarksPendingEventsPublishedExactlyOnce() {
        OutboxEvent first = pending("payment.created");
        OutboxEvent second = pending("payment.captured");
        OutboxRelay relay = new OutboxRelay(outbox);

        relay.drain();

        assertNotNull(outbox.findById(first.getId()).orElseThrow().getPublishedAt());
        assertNotNull(outbox.findById(second.getId()).orElseThrow().getPublishedAt());
        assertEquals(1, outbox.findById(first.getId()).orElseThrow().getAttempts());
        assertTrue(outbox.findUnpublished(PageRequest.of(0, 10)).isEmpty());

        // a second tick must not touch already-published rows
        Instant publishedAt = outbox.findById(first.getId()).orElseThrow().getPublishedAt();
        relay.drain();
        assertEquals(publishedAt, outbox.findById(first.getId()).orElseThrow().getPublishedAt());
        assertEquals(1, outbox.findById(first.getId()).orElseThrow().getAttempts());
    }

    @Test
    void bulkMarkNeverRestampsAPublishedRow() {
        OutboxEvent event = pending("payment.created");
        Instant first = Instant.parse("2026-12-09T00:00:00Z");
        assertEquals(1, outbox.markPublished(List.of(event.getId()), first));
        // a racing relay holding the same stale batch updates nothing
        assertEquals(0, outbox.markPublished(List.of(event.getId()), first.plusSeconds(5)));
        assertEquals(first, outbox.findById(event.getId()).orElseThrow().getPublishedAt());
    }

    @Test
    void drainProcessesAtMostFiftyPerTick() {
        for (int i = 0; i < 51; i++) {
            pending("payment.created");
        }
        OutboxRelay relay = new OutboxRelay(outbox);

        relay.drain();
        assertEquals(1, outbox.findUnpublished(PageRequest.of(0, 100)).size());

        relay.drain();
        assertTrue(outbox.findUnpublished(PageRequest.of(0, 100)).isEmpty());
    }
}
