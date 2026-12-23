package io.paylab.gateway.web;

import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.paylab.gateway.idempotency.IdempotencyService;
import io.paylab.gateway.rpc.RpcClients;
import io.paylab.gateway.service.PaymentService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

/**
 * Error envelope over the real controller + advice (standalone MockMvc, no application
 * context): every failure is an ApiError with a trace id, and none leaks Java internals.
 */
class ApiExceptionHandlerTest {

    private PaymentService paymentService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        paymentService = mock(PaymentService.class);
        PaymentController controller = new PaymentController(
                paymentService, mock(IdempotencyService.class), mock(RpcClients.class), new ObjectMapper(), false);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    @Test
    void beanValidationListsFieldsWithoutMethodSignatures() throws Exception {
        mvc.perform(post("/api/payments")
                        .header("Idempotency-Key", "k1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"payerId\":\"\",\"merchantId\":\"m\",\"sourceCurrency\":\"SGD\","
                                + "\"targetCurrency\":\"MYR\",\"amount\":-5}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_request"))
                .andExpect(jsonPath("$.message", allOf(containsString("amount"), containsString("payerId"))))
                .andExpect(jsonPath("$.message", not(containsString("io.paylab"))))
                .andExpect(jsonPath("$.message", not(containsString("-5"))))
                .andExpect(jsonPath("$.traceId").isNotEmpty());
    }

    @Test
    void malformedJsonGetsGenericMessage() throws Exception {
        mvc.perform(post("/api/payments")
                        .header("Idempotency-Key", "k1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\": \"not-a-number\""))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("invalid_request"))
                .andExpect(jsonPath("$.message", not(containsString("java."))))
                .andExpect(jsonPath("$.message", not(containsString("jackson"))));
    }

    @Test
    void typeMismatchNamesOnlyTheParameter() throws Exception {
        mvc.perform(get("/api/payments").param("limit", "lots"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("parameter 'limit' has an invalid value"));
    }

    @Test
    void missingIdempotencyKeyKeepsItsCode() throws Exception {
        mvc.perform(post("/api/payments/pay_1/capture"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("missing_header"))
                .andExpect(jsonPath("$.message").value("missing required header Idempotency-Key"));
    }

    @Test
    void notFoundUsesTheEnvelope() throws Exception {
        when(paymentService.get(anyString()))
                .thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "payment not found: pay_x"));
        mvc.perform(get("/api/payments/pay_x"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("not_found"))
                .andExpect(jsonPath("$.message").value("payment not found: pay_x"))
                .andExpect(jsonPath("$.traceId").isNotEmpty());
    }

    @Test
    void wrongMethodIs405NotA500() throws Exception {
        mvc.perform(delete("/api/payments/pay_1"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.error").value("method_not_allowed"));
    }

    @Test
    void unexpectedFailureHidesItsMessage() throws Exception {
        when(paymentService.get(anyString()))
                .thenThrow(new DataAccessResourceFailureException(
                        "Communications link failure to jdbc:mysql://oceanbase:2881/paylab_gateway"));
        mvc.perform(get("/api/payments/pay_1"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("internal_error"))
                .andExpect(jsonPath("$.traceId").isNotEmpty())
                .andExpect(content().string(not(containsString("jdbc"))));
    }

    @Test
    void optimisticLockConflictIs409() throws Exception {
        when(paymentService.get(anyString()))
                .thenThrow(new ObjectOptimisticLockingFailureException("io.paylab.gateway.domain.Payment", "pay_1"));
        mvc.perform(get("/api/payments/pay_1"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("concurrent_modification"))
                .andExpect(content().string(not(containsString("io.paylab"))));
    }

    @Test
    void illegalStateIsAnInternalErrorNotAClientConflict() throws Exception {
        when(paymentService.get(anyString()))
                .thenThrow(new IllegalStateException("EntityManagerFactory is closed: jdbc:mysql://oceanbase:2881"));
        mvc.perform(get("/api/payments/pay_1"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.error").value("internal_error"))
                .andExpect(content().string(not(containsString("EntityManager"))));
    }
}
