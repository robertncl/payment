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

    @Query("select o from OutboxEvent o where o.publishedAt is null order by o.id asc")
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
