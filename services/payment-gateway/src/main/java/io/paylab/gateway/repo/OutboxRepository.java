package io.paylab.gateway.repo;

import io.paylab.gateway.outbox.OutboxEvent;
import java.time.Instant;
import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface OutboxRepository extends JpaRepository<OutboxEvent, Long> {

    /**
     * Oldest unpublished events, locked. FOR UPDATE is what makes Seata check the global lock
     * under {@code @GlobalLock}; without it the relay sees events of captures that may still
     * roll back. Native, so that the statement Seata parses is exactly this one.
     */
    @Query(
            value = "SELECT * FROM outbox_events WHERE published_at IS NULL ORDER BY id FOR UPDATE",
            countQuery = "SELECT COUNT(*) FROM outbox_events WHERE published_at IS NULL",
            nativeQuery = true)
    List<OutboxEvent> findUnpublished(Pageable pageable);

    /**
     * Marks a relayed batch published in one statement instead of one UPDATE per row. The
     * {@code publishedAt is null} guard keeps a row from being re-stamped if two relays raced
     * on it. Clears the persistence context so callers never read the stale, unpublished copy.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("update OutboxEvent o set o.publishedAt = :at, o.attempts = o.attempts + 1"
            + " where o.id in :ids and o.publishedAt is null")
    int markPublished(@Param("ids") List<Long> ids, @Param("at") Instant at);
}
