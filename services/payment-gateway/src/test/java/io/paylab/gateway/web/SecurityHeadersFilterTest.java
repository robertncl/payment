package io.paylab.gateway.web;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.paylab.gateway.idempotency.IdempotencyService;
import io.paylab.gateway.rpc.RpcClients;
import io.paylab.gateway.service.PaymentService;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Payment data is never cacheable or sniffable, on success and on failure alike. */
class SecurityHeadersFilterTest {

    private PaymentService paymentService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        paymentService = mock(PaymentService.class);
        PaymentController controller = new PaymentController(
                paymentService, mock(IdempotencyService.class), mock(RpcClients.class), new ObjectMapper(), false);
        mvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ApiExceptionHandler())
                .addFilters(new SecurityHeadersFilter())
                .build();
    }

    private static void expectHeaders(ResultActions result) throws Exception {
        result.andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'"));
    }

    @Test
    void successCarriesTheHeaders() throws Exception {
        when(paymentService.list(isNull(), anyInt())).thenReturn(List.of());
        expectHeaders(mvc.perform(get("/api/payments")).andExpect(status().isOk()));
    }

    @Test
    void errorCarriesTheHeaders() throws Exception {
        when(paymentService.get(anyString())).thenThrow(new RuntimeException("boom"));
        expectHeaders(mvc.perform(get("/api/payments/pay_1")).andExpect(status().isInternalServerError()));
    }
}
