package io.paylab.gateway.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.paylab.gateway.web.PaymentDtos.CreatePaymentRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.math.BigDecimal;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Bean-validation rules on the create body, checked without an application context. */
class CreatePaymentRequestValidationTest {

    private static ValidatorFactory factory;
    private static Validator validator;

    @BeforeAll
    static void setUp() {
        factory = Validation.buildDefaultValidatorFactory();
        validator = factory.getValidator();
    }

    @AfterAll
    static void tearDown() {
        factory.close();
    }

    private static Set<ConstraintViolation<CreatePaymentRequest>> violations(String payerId, String merchantId) {
        return validator.validate(
                new CreatePaymentRequest(payerId, merchantId, "SGD", "MYR", new BigDecimal("100.0000")));
    }

    /** Every id the e2e suite, k6 script and portal use must stay valid. */
    @ParameterizedTest
    @ValueSource(strings = {"payer-1", "p", "payer-k6-3-17-1733700000000", "payer-e2e-chaos-ab12cd34", "Payer_9.x"})
    void acceptsPlainIds(String id) {
        assertTrue(violations(id, id).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "payer-denylisted​", // zero-width space: denylist evasion
                "payer-denylisted ", // trailing space
                " payer-1", // leading space
                "payer\n-1", // log / audit-line injection
                "payer:1", // account-id namespace separator
                "-payer", // must start with a letter or digit
                "pаyer-1" // Cyrillic 'а' look-alike
            })
    void rejectsIdsOutsideTheSafeCharset(String id) {
        assertEquals(1, violations(id, "merchant-1").size());
        assertEquals(1, violations("payer-1", id).size());
    }
}
