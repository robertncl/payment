package io.paylab.gateway.repo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.paylab.gateway.domain.Payment;
import io.paylab.gateway.domain.PaymentStatus;
import io.paylab.gateway.idempotency.IdempotencyRecord;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Instant;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.dao.DataIntegrityViolationException;

/** Entities with assigned ids must be inserted with one statement, not SELECT + INSERT. */
@DataJpaTest(
        properties = {"spring.test.database.replace=NONE", "spring.jpa.properties.hibernate.generate_statistics=true"})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class InsertStatementCountTest {

    private static final Instant NOW = Instant.parse("2026-12-23T00:00:00Z");

    @Autowired
    private PaymentRepository payments;

    @Autowired
    private IdempotencyRepository keys;

    @Autowired
    private EntityManager em;

    private Statistics stats;

    @BeforeEach
    void setUp() {
        stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        stats.clear();
    }

    private static Payment payment(String id) {
        return new Payment(id, "p", "m", "SGD", "MYR", new BigDecimal("10.0000"), new BigDecimal("0.1000"), NOW);
    }

    @Test
    void newPaymentIsOneStatementAndLaterSavesStillUpdate() {
        payments.saveAndFlush(payment("pay_n1"));
        assertEquals(1, stats.getPrepareStatementCount());

        em.clear();
        Payment loaded = payments.findById("pay_n1").orElseThrow();
        loaded.transitionTo(PaymentStatus.RISK_APPROVED, NOW);
        payments.saveAndFlush(loaded);
        em.clear();
        assertEquals(
                PaymentStatus.RISK_APPROVED,
                payments.findById("pay_n1").orElseThrow().getStatus());
    }

    @Test
    void newIdempotencyKeyIsOneStatement() {
        keys.saveAndFlush(new IdempotencyRecord("k_n1", "POST/x", "h", NOW));
        assertEquals(1, stats.getPrepareStatementCount());
    }

    /** The race IdempotencyService.begin handles: a duplicate must fail, never overwrite. */
    @Test
    void duplicateKeyIsRejectedByTheDatabase() {
        keys.saveAndFlush(new IdempotencyRecord("k_n2", "POST/x", "h", NOW));
        em.clear();
        assertThrows(
                DataIntegrityViolationException.class,
                () -> keys.saveAndFlush(new IdempotencyRecord("k_n2", "POST/y", "other", NOW)));
    }
}
