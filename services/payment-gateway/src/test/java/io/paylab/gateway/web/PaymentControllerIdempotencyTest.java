package io.paylab.gateway.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.paylab.gateway.domain.IllegalTransitionException;
import io.paylab.gateway.domain.Payment;
import io.paylab.gateway.domain.PaymentStatus;
import io.paylab.gateway.idempotency.IdempotencyService;
import io.paylab.gateway.idempotency.IdempotencyService.Outcome;
import io.paylab.gateway.rpc.RpcClients;
import io.paylab.gateway.service.PaymentService;
import java.math.BigDecimal;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.ResponseEntity;

/** The replay-or-execute wrapper: when the idempotency claim may and may not be released. */
class PaymentControllerIdempotencyTest {

    private static final String KEY = "key-1";
    private static final String PAYMENT_ID = "pay_1";

    private PaymentService paymentService;
    private IdempotencyService idempotency;
    private PaymentController controller;

    @BeforeEach
    void setUp() {
        paymentService = mock(PaymentService.class);
        idempotency = mock(IdempotencyService.class);
        when(idempotency.begin(anyString(), anyString(), anyString())).thenReturn(new Outcome.FirstCall());
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        controller = new PaymentController(paymentService, idempotency, mock(RpcClients.class), mapper, false);
    }

    private static Payment payment() {
        return new Payment(
                PAYMENT_ID,
                "payer-1",
                "merchant-1",
                "SGD",
                "MYR",
                new BigDecimal("100.0000"),
                new BigDecimal("1.0000"),
                Instant.parse("2026-12-09T00:00:00Z"));
    }

    @Test
    void successStoresResponseAndKeepsClaim() {
        when(paymentService.capture(PAYMENT_ID, false)).thenReturn(payment());

        ResponseEntity<String> response = controller.capture(KEY, null, PAYMENT_ID);

        assertEquals(200, response.getStatusCode().value());
        verify(idempotency).complete(eq(KEY), eq(200), eq(response.getBody()), eq(PAYMENT_ID));
        verify(idempotency, never()).release(anyString());
    }

    @Test
    void businessFailureReleasesClaimForRetry() {
        IllegalTransitionException failure =
                new IllegalTransitionException(PaymentStatus.CREATED, PaymentStatus.CAPTURED);
        when(paymentService.capture(PAYMENT_ID, false)).thenThrow(failure);

        assertSame(failure, assertThrows(RuntimeException.class, () -> controller.capture(KEY, null, PAYMENT_ID)));
        verify(idempotency).release(KEY);
        verify(idempotency, never()).complete(anyString(), anyInt(), anyString(), any());
    }

    @Test
    void failureToRecordResponseAfterSideEffectNeverReleasesClaim() {
        when(paymentService.capture(PAYMENT_ID, false)).thenReturn(payment());
        doThrow(new DataAccessResourceFailureException("db blip"))
                .when(idempotency)
                .complete(anyString(), anyInt(), anyString(), any());

        assertThrows(DataAccessResourceFailureException.class, () -> controller.capture(KEY, null, PAYMENT_ID));
        // releasing here would let a same-key retry capture (or create) a second time
        verify(idempotency, never()).release(anyString());
    }

    @Test
    void failedReleaseDoesNotMaskBusinessFailure() {
        IllegalTransitionException failure =
                new IllegalTransitionException(PaymentStatus.CREATED, PaymentStatus.CAPTURED);
        when(paymentService.capture(PAYMENT_ID, false)).thenThrow(failure);
        DataAccessResourceFailureException releaseFailure = new DataAccessResourceFailureException("db blip");
        doThrow(releaseFailure).when(idempotency).release(KEY);

        RuntimeException thrown = assertThrows(RuntimeException.class, () -> controller.capture(KEY, null, PAYMENT_ID));
        assertSame(failure, thrown);
        assertSame(releaseFailure, thrown.getSuppressed()[0]);
    }
}
