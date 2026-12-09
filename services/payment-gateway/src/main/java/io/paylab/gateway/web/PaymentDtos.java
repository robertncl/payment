package io.paylab.gateway.web;

import io.paylab.gateway.domain.Payment;
import io.paylab.gateway.domain.PaymentEvent;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;

public final class PaymentDtos {

    /**
     * Allowed party-id characters: ASCII letters, digits, '.', '_' and '-', starting with a letter
     * or digit. Ids are matched verbatim against the risk denylist and become ledger account ids
     * and log/audit text, so whitespace, control, zero-width or look-alike Unicode characters
     * would let "payer-denylisted\u200b" slip past the denylist as a distinct identity, and ':'
     * would blur the "payer:" / "merchant:" / "house:" account-id namespaces.
     */
    public static final String PARTY_ID_PATTERN = "[A-Za-z0-9][A-Za-z0-9._-]*";

    /**
     * Party ids are capped at 55 chars: the ledger derives account ids "payer:&lt;id&gt;" /
     * "merchant:&lt;id&gt;" into VARCHAR(64) columns, so longer ids would be accepted here and then
     * fail every capture.
     */
    public record CreatePaymentRequest(
            @NotBlank @Size(max = 55) @Pattern(regexp = PARTY_ID_PATTERN)
            String payerId,

            @NotBlank @Size(max = 55) @Pattern(regexp = PARTY_ID_PATTERN)
            String merchantId,

            @NotBlank @Size(min = 3, max = 3) String sourceCurrency,
            @NotBlank @Size(min = 3, max = 3) String targetCurrency,

            @NotNull @Positive @Digits(integer = 16, fraction = 4)
            BigDecimal amount) {}

    public record PaymentResponse(
            String id,
            String status,
            String payerId,
            String merchantId,
            String sourceCurrency,
            String targetCurrency,
            BigDecimal amount,
            BigDecimal feeAmount,
            BigDecimal targetAmount,
            BigDecimal fxRate,
            String fxQuoteId,
            Instant createdAt,
            Instant updatedAt) {

        public static PaymentResponse from(Payment p) {
            return new PaymentResponse(
                    p.getId(),
                    p.getStatus().name(),
                    p.getPayerId(),
                    p.getMerchantId(),
                    p.getSourceCurrency(),
                    p.getTargetCurrency(),
                    p.getAmount(),
                    p.getFeeAmount(),
                    p.getTargetAmount(),
                    p.getFxRate(),
                    p.getFxQuoteId(),
                    p.getCreatedAt(),
                    p.getUpdatedAt());
        }
    }

    public record PaymentEventResponse(String fromStatus, String toStatus, String detail, Instant occurredAt) {
        public static PaymentEventResponse from(PaymentEvent e) {
            return new PaymentEventResponse(e.getFromStatus(), e.getToStatus(), e.getDetail(), e.getOccurredAt());
        }
    }

    public record ApiError(String error, String message, String traceId) {}

    private PaymentDtos() {}
}
