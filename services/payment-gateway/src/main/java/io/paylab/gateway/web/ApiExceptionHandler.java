package io.paylab.gateway.web;

import com.alipay.sofa.rpc.core.exception.SofaRpcException;
import io.paylab.gateway.chaos.ChaosFailureException;
import io.paylab.gateway.domain.IllegalTransitionException;
import io.paylab.gateway.idempotency.IdempotencyService;
import io.paylab.gateway.web.PaymentDtos.ApiError;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.TypeMismatchException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.FieldError;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Every error leaves the gateway as an {@link ApiError} with the trace id, and none carries
 * internal detail: framework exceptions (validation, unreadable bodies, type mismatches, 404/405)
 * are rendered from {@link ResponseEntityExceptionHandler} with a client-safe message instead of
 * their {@code getMessage()} — which names controller method signatures, Java types and parser
 * internals — and anything unanticipated becomes a generic 500 that is logged, not echoed.
 */
@RestControllerAdvice
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(IllegalTransitionException.class)
    public ResponseEntity<ApiError> illegalTransition(IllegalTransitionException e) {
        return error(HttpStatus.CONFLICT, "illegal_transition", e.getMessage());
    }

    @ExceptionHandler(IdempotencyService.ConflictException.class)
    public ResponseEntity<ApiError> idempotencyConflict(IdempotencyService.ConflictException e) {
        return error(HttpStatus.UNPROCESSABLE_ENTITY, "idempotency_key_reuse", e.getMessage());
    }

    @ExceptionHandler(IdempotencyService.InFlightException.class)
    public ResponseEntity<ApiError> inFlight(IdempotencyService.InFlightException e) {
        return error(HttpStatus.CONFLICT, "request_in_flight", e.getMessage());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiError> badRequest(IllegalArgumentException e) {
        return error(HttpStatus.BAD_REQUEST, "invalid_request", e.getMessage());
    }

    /** Two writers raced on the same payment row (@Version); the loser may simply retry. */
    @ExceptionHandler(OptimisticLockingFailureException.class)
    public ResponseEntity<ApiError> concurrentModification(OptimisticLockingFailureException e) {
        return error(HttpStatus.CONFLICT, "concurrent_modification", "the payment was modified concurrently; retry");
    }

    /**
     * RPC framework failures carry provider addresses and remote stack details in the message:
     * log them, but give the client only a generic reason plus the trace id to correlate.
     */
    @ExceptionHandler(SofaRpcException.class)
    public ResponseEntity<ApiError> rpcFailure(SofaRpcException e) {
        log.warn("downstream RPC failure (errorType={})", e.getErrorType(), e);
        return error(HttpStatus.BAD_GATEWAY, "downstream_unavailable", "a downstream service is unavailable");
    }

    /** Forced-rollback gate: the injected fault surfaces as a plain 500 with a marker code. */
    @ExceptionHandler(ChaosFailureException.class)
    public ResponseEntity<ApiError> chaos(ChaosFailureException e) {
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "chaos_injected", e.getMessage());
    }

    /**
     * Last resort (database down, bugs, broken invariants): IllegalStateException lands here on
     * purpose. Frameworks throw it for internal faults, so it is neither a client-side conflict
     * nor safe to echo; real conflicts have their own exception types above. Messages of arbitrary exceptions may hold SQL, JDBC
     * URLs or stack details, so the client gets the trace id to quote and the log gets the rest.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> unexpected(Exception e) {
        String traceId = TraceIdResponseFilter.currentTraceId();
        log.error("unhandled exception (traceId={})", traceId, e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .contentType(MediaType.APPLICATION_JSON)
                .body(new ApiError("internal_error", "unexpected error; quote the trace id when reporting", traceId));
    }

    /** Funnel for every Spring MVC exception {@link ResponseEntityExceptionHandler} maps. */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            Exception ex, Object body, HttpHeaders headers, HttpStatusCode statusCode, WebRequest request) {
        if (ex instanceof HttpMediaTypeNotAcceptableException) {
            // the client accepts no JSON, so a JSON error body could not be written either
            return ResponseEntity.status(statusCode).headers(headers).build();
        }
        if (statusCode.is5xxServerError()) {
            log.warn("request failed with {}", statusCode.value(), ex);
        }
        ApiError error = new ApiError(codeFor(ex, statusCode), clientMessage(ex, statusCode), traceId());
        return ResponseEntity.status(statusCode)
                .headers(headers)
                .contentType(MediaType.APPLICATION_JSON)
                .body(error);
    }

    private static String codeFor(Exception ex, HttpStatusCode status) {
        if (ex instanceof MissingRequestHeaderException) {
            return "missing_header";
        }
        return switch (status.value()) {
            case 400 -> "invalid_request";
            case 404 -> "not_found";
            case 405 -> "method_not_allowed";
            case 415 -> "unsupported_media_type";
            default -> "http_" + status.value();
        };
    }

    /** Built from structured fields only; never the exception's own message. */
    private static String clientMessage(Exception ex, HttpStatusCode status) {
        if (ex instanceof MethodArgumentNotValidException invalid) {
            // field + constraint message; the rejected value is not echoed back
            return invalid.getBindingResult().getFieldErrors().stream()
                    .map(ApiExceptionHandler::describe)
                    .sorted()
                    .collect(Collectors.joining("; "));
        }
        if (ex instanceof HttpMessageNotReadableException) {
            return "request body is missing or is not valid JSON for this endpoint";
        }
        if (ex instanceof MethodArgumentTypeMismatchException mismatch) {
            return "parameter '" + mismatch.getName() + "' has an invalid value";
        }
        if (ex instanceof TypeMismatchException mismatch && mismatch.getPropertyName() != null) {
            return "parameter '" + mismatch.getPropertyName() + "' has an invalid value";
        }
        if (ex instanceof MissingRequestHeaderException missing) {
            return "missing required header " + missing.getHeaderName();
        }
        if (ex instanceof ResponseStatusException rse && rse.getReason() != null) {
            return rse.getReason(); // set by our own code, e.g. "payment not found: <id>"
        }
        HttpStatus known = HttpStatus.resolve(status.value());
        return known == null ? "request failed" : known.getReasonPhrase();
    }

    private static String describe(FieldError fieldError) {
        return fieldError.getField() + ": " + fieldError.getDefaultMessage();
    }

    private static String traceId() {
        return TraceIdResponseFilter.currentTraceId();
    }

    private ResponseEntity<ApiError> error(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status).body(new ApiError(code, message, traceId()));
    }
}
