package net.shamansoft.cookbook;

import jakarta.servlet.http.HttpServletRequest;
import net.shamansoft.cookbook.dto.ErrorResponse;
import java.time.Clock;
import net.shamansoft.cookbook.entitlement.CreditPurchaseException;
import net.shamansoft.cookbook.entitlement.FirestoreCreditPurchases.PaymentAlreadyUsedException;
import net.shamansoft.cookbook.entitlement.EntitlementAuthException;
import net.shamansoft.cookbook.entitlement.EntitlementException;
import net.shamansoft.cookbook.entitlement.EntitlementOutcome;
import net.shamansoft.cookbook.entitlement.EntitlementResult;
import net.shamansoft.cookbook.entitlement.dto.QuotaErrorResponse;
import net.shamansoft.cookbook.exception.DatabaseUnavailableException;
import net.shamansoft.cookbook.exception.GoogleDriveException;
import net.shamansoft.cookbook.exception.InvalidRecipeFormatException;
import net.shamansoft.cookbook.exception.RecipeNotFoundException;
import net.shamansoft.cookbook.exception.StorageNotConnectedException;
import net.shamansoft.cookbook.exception.UrlFetchException;
import net.shamansoft.cookbook.exception.UserNotFoundException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.BindingResult;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;

import javax.naming.AuthenticationException;
import java.io.IOException;
import java.time.Instant;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
public class CookbookExceptionHandlerTest {

    @Mock
    private HttpServletRequest httpServletRequest;

    @Mock
    private Clock clock;

    @InjectMocks
    private CookbookExceptionHandler controller;

    @Test
    void handleIOExceptionReturnsProperResponse() {
        when(httpServletRequest.getRequestURI()).thenReturn("/recipe");

        IOException testException = new IOException("Test error message");

        var response = controller.handleIOException(testException, httpServletRequest);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("status", 400);
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("error", "IO Error");
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("message", "Test error message");
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("path", "/recipe");
    }

    @Test
    void handleGeneralExceptionReturnsInternalServerError() {
        when(httpServletRequest.getRequestURI()).thenReturn("/recipe");

        RuntimeException testException = new RuntimeException("Unexpected error");

        var response = controller.handleGeneralException(testException, httpServletRequest);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("status", 500);
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("error", "Internal Server Error");
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("path", "/recipe");
    }

    @Test
    void handleClientExceptionReturns500() {
        when(httpServletRequest.getRequestURI()).thenReturn("/recipe");

        RuntimeException testException = new RuntimeException("Client error");

        var response = controller.handleGeneralException(testException, httpServletRequest);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("status", 500);
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("error", "Internal Server Error");
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("path", "/recipe");
    }

    @Test
    void ioExceptionFromDecompressionReturnsBadRequest() throws IOException {
        HttpServletRequest mockRequest = mock(HttpServletRequest.class);
        when(mockRequest.getRequestURI()).thenReturn("/recipe");

        ResponseEntity<ErrorResponse> response = controller.handleIOException(
                new IOException("Decompression failed"), mockRequest);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        Object body = response.getBody();
        assertThat(body).isInstanceOf(ErrorResponse.class);

        ErrorResponse errorResponse = (ErrorResponse) body;
        assertThat(errorResponse.getMessage()).isEqualTo("Decompression failed");
        assertThat(errorResponse.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST.value());
        assertThat(errorResponse.getError()).isEqualTo("IO Error");
        assertThat(errorResponse.getPath()).isEqualTo("/recipe");
    }

    @Test
    void validationExceptionReturnsBadRequest() {
        MethodArgumentNotValidException ex = mock(MethodArgumentNotValidException.class);
        BindingResult bindingResult = mock(BindingResult.class);
        FieldError fieldError = mock(FieldError.class);
        when(ex.getBindingResult()).thenReturn(bindingResult);
        when(bindingResult.getFieldErrors()).thenReturn(java.util.Collections.singletonList(fieldError));
        when(fieldError.getDefaultMessage()).thenReturn("Title is required");
        when(fieldError.getField()).thenReturn("title");

        HttpServletRequest mockRequest = mock(HttpServletRequest.class);
        when(mockRequest.getRequestURI()).thenReturn("/recipe");

        ResponseEntity<ErrorResponse> response = controller.handleValidationException(ex, mockRequest);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        Object body = response.getBody();
        assertThat(body).isInstanceOf(ErrorResponse.class);

        ErrorResponse errorResponse = (ErrorResponse) body;
        assertThat(errorResponse.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST.value());
        assertThat(errorResponse.getError()).isEqualTo("Validation Error");
        assertThat(errorResponse.getPath()).isEqualTo("/recipe");

        assertThat(errorResponse.getValidationErrors()).hasSize(1);
        ErrorResponse.ValidationError validationError = errorResponse.getValidationErrors().get(0);
        assertThat(validationError.getField()).isEqualTo("title");
        assertThat(validationError.getMessage()).isEqualTo("Title is required");
    }

    @Test
    void unknownPathReturnsNotFoundInsteadOfServerError() {
        when(httpServletRequest.getMethod()).thenReturn("GET");
        when(httpServletRequest.getRequestURI()).thenReturn("/debug/anything");

        var response = controller.handleNoResourceFound(
                new org.springframework.web.servlet.resource.NoResourceFoundException(
                        org.springframework.http.HttpMethod.GET, "/debug/anything", "debug/anything"),
                httpServletRequest);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody().getPath()).isEqualTo("/debug/anything");
    }

    @Test
    void wrongMethodReturnsMethodNotAllowedWithAllowHeader() {
        when(httpServletRequest.getMethod()).thenReturn("PUT");
        when(httpServletRequest.getRequestURI()).thenReturn("/v1/recipes");

        var response = controller.handleMethodNotSupported(
                new org.springframework.web.HttpRequestMethodNotSupportedException("PUT", List.of("GET", "POST")),
                httpServletRequest);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
        assertThat(response.getHeaders().getAllow())
                .containsExactlyInAnyOrder(org.springframework.http.HttpMethod.GET, org.springframework.http.HttpMethod.POST);
    }

    @Test
    void generalExceptionHandlerReturnsInternalServerError() {
        HttpServletRequest mockRequest = mock(HttpServletRequest.class);
        when(mockRequest.getRequestURI()).thenReturn("/recipe");

        RuntimeException exception = new RuntimeException("Something unexpected happened");

        ResponseEntity<ErrorResponse> response = controller.handleGeneralException(exception, mockRequest);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);

        Object body = response.getBody();
        assertThat(body).isInstanceOf(ErrorResponse.class);

        ErrorResponse errorResponse = (ErrorResponse) body;
        assertThat(errorResponse.getStatus()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR.value());
        assertThat(errorResponse.getError()).isEqualTo("Internal Server Error");
        assertThat(errorResponse.getMessage()).isEqualTo("An unexpected error occurred. Please try again later.");
        assertThat(errorResponse.getPath()).isEqualTo("/recipe");
        assertThat(errorResponse.getMessage()).doesNotContain("Something unexpected happened");
    }

    @Test
    void handleStorageNotConnectedReturnsPreconditionRequired() {
        when(httpServletRequest.getRequestURI()).thenReturn("/v1/storage/google-drive/status");

        StorageNotConnectedException testException =
                new StorageNotConnectedException("No storage configured");

        var response = controller.handleStorageNotConnected(testException, httpServletRequest);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.PRECONDITION_REQUIRED);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("status", 428);
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("error", "Storage Not Connected");
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("message", "No storage configured");
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("path", "/v1/storage/google-drive/status");
    }

    @Test
    void handleUserNotFoundReturnsNotFound() {
        when(httpServletRequest.getRequestURI()).thenReturn("/v1/storage/google-drive/connect");

        UserNotFoundException testException =
                new UserNotFoundException("User profile not found: test-user-123");

        var response = controller.handleUserNotFound(testException, httpServletRequest);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("status", 404);
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("error", "User Not Found");
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("message", "User profile not found: test-user-123");
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("path", "/v1/storage/google-drive/connect");
    }

    @Test
    void handleDatabaseUnavailableReturnsServiceUnavailable() {
        when(httpServletRequest.getRequestURI()).thenReturn("/v1/storage/google-drive/connect");

        DatabaseUnavailableException testException =
                new DatabaseUnavailableException("Firestore connection timeout");

        var response = controller.handleDatabaseUnavailable(testException, httpServletRequest);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("status", 503);
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("error", "Service Unavailable");
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("path", "/v1/storage/google-drive/connect");
        assertThat(response.getBody()).hasFieldOrPropertyWithValue(
                "message",
                "Database temporarily unavailable. Please try again later."
        );
    }

    @Test
    void handleUrlFetchExceptionReturnsUnprocessableEntity() {
        when(httpServletRequest.getRequestURI()).thenReturn("/v1/recipes");

        UrlFetchException testException = new UrlFetchException("https://example.com", 403);

        var response = controller.handleUrlFetchException(testException, httpServletRequest);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("status", 422);
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("error", "URL Not Accessible");
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("message", testException.getMessage());
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("path", "/v1/recipes");
    }

    @Test
    void handleAuthExceptionReturnsUnauthorized() {
        when(httpServletRequest.getRequestURI()).thenReturn("/v1/recipes");

        AuthenticationException testException = new AuthenticationException("Invalid or expired token");

        var response = controller.handleAuthException(testException, httpServletRequest);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("status", 401);
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("error", "Authentication Error");
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("message", "Invalid or expired token");
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("path", "/v1/recipes");
    }

    @Test
    void handleRecipeNotFoundReturnsNotFound() {
        when(httpServletRequest.getRequestURI()).thenReturn("/v1/recipes/file-abc-123");

        RecipeNotFoundException testException = new RecipeNotFoundException("Recipe not found: file-abc-123");

        var response = controller.handleRecipeNotFound(testException, httpServletRequest);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("status", 404);
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("error", "Recipe Not Found");
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("message", "Recipe not found: file-abc-123");
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("path", "/v1/recipes/file-abc-123");
    }

    @Test
    void handleInvalidRecipeFormatReturnsUnprocessableEntity() {
        when(httpServletRequest.getRequestURI()).thenReturn("/v1/recipes/file-abc-123");

        InvalidRecipeFormatException testException =
                new InvalidRecipeFormatException("Unexpected YAML token at line 5");

        var response = controller.handleInvalidRecipeFormat(testException, httpServletRequest);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("status", 422);
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("error", "Invalid Recipe Format");
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("path", "/v1/recipes/file-abc-123");
        Object body = response.getBody();
        assertThat(body).isInstanceOf(ErrorResponse.class);
        assertThat(((ErrorResponse) body).getMessage()).contains("Unexpected YAML token at line 5");
    }

    @Test
    void handleGoogleDriveExceptionReturnsBadGateway() {
        when(httpServletRequest.getRequestURI()).thenReturn("/v1/recipes");

        GoogleDriveException testException = new GoogleDriveException("Drive API quota exceeded");

        var response = controller.handleGoogleDriveException(testException, httpServletRequest);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("status", 502);
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("error", "Google Drive Error");
        assertThat(response.getBody()).hasFieldOrPropertyWithValue("path", "/v1/recipes");
        Object body = response.getBody();
        assertThat(body).isInstanceOf(ErrorResponse.class);
        assertThat(((ErrorResponse) body).getMessage()).contains("Drive API quota exceeded");
    }

    // --- EntitlementException (HTTP 429) ---

    @Test
    void handleEntitlementException_returns429() {
        when(httpServletRequest.getRequestURI()).thenReturn("/v1/recipes");
        Instant resetsAt = Instant.parse("2026-03-09T00:00:00Z");
        when(clock.instant()).thenReturn(Instant.parse("2026-03-08T10:00:00Z"));
        EntitlementResult result = new EntitlementResult(false, EntitlementOutcome.DENIED_QUOTA, 0, null, resetsAt);

        ResponseEntity<QuotaErrorResponse> response =
                controller.handleEntitlementException(new EntitlementException(result), httpServletRequest);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test
    void handleEntitlementException_bodyHasQuotaExceededError() {
        when(httpServletRequest.getRequestURI()).thenReturn("/v1/recipes");
        Instant resetsAt = Instant.parse("2026-03-09T00:00:00Z");
        when(clock.instant()).thenReturn(Instant.parse("2026-03-08T10:00:00Z"));
        EntitlementResult result = new EntitlementResult(false, EntitlementOutcome.DENIED_QUOTA, 0, null, resetsAt);

        ResponseEntity<QuotaErrorResponse> response =
                controller.handleEntitlementException(new EntitlementException(result), httpServletRequest);

        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().error()).isEqualTo("QUOTA_EXCEEDED");
        assertThat(response.getBody().remainingQuota()).isEqualTo(0);
        assertThat(response.getBody().remainingCredits()).isNull();
        assertThat(response.getBody().resetsAt()).isEqualTo(resetsAt);
    }

    @Test
    void handleEntitlementException_withResetsAt_includesRetryAfterHeader() {
        when(httpServletRequest.getRequestURI()).thenReturn("/v1/recipes");
        Instant now = Instant.parse("2026-03-08T10:00:00Z");
        Instant future = now.plusSeconds(3600);
        when(clock.instant()).thenReturn(now);
        EntitlementResult result = new EntitlementResult(false, EntitlementOutcome.DENIED_QUOTA, 0, null, future);

        ResponseEntity<QuotaErrorResponse> response =
                controller.handleEntitlementException(new EntitlementException(result), httpServletRequest);

        assertThat(response.getHeaders().getFirst("Retry-After")).isNotNull();
        long retryAfter = Long.parseLong(response.getHeaders().getFirst("Retry-After"));
        assertThat(retryAfter).isGreaterThan(0).isLessThanOrEqualTo(3600);
    }

    @Test
    void handleEntitlementException_withNullResetsAt_noRetryAfterHeader() {
        when(httpServletRequest.getRequestURI()).thenReturn("/v1/recipes");
        EntitlementResult result = new EntitlementResult(false, EntitlementOutcome.DENIED_QUOTA, 0, null, null);

        ResponseEntity<QuotaErrorResponse> response =
                controller.handleEntitlementException(new EntitlementException(result), httpServletRequest);

        assertThat(response.getHeaders().getFirst("Retry-After")).isNull();
    }

    @Test
    void handleEntitlementAuthException_returnsUnauthorized() {
        when(httpServletRequest.getRequestURI()).thenReturn("/v1/recipes");

        EntitlementAuthException ex = new EntitlementAuthException("userId not set in request context");

        ResponseEntity<ErrorResponse> response = controller.handleEntitlementAuthException(ex, httpServletRequest);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        Object body = response.getBody();
        assertThat(body).isInstanceOf(ErrorResponse.class);
        assertThat(((ErrorResponse) body).getStatus()).isEqualTo(401);
        assertThat(((ErrorResponse) body).getError()).isEqualTo("Unauthorized");
        assertThat(((ErrorResponse) body).getMessage()).isEqualTo("Authentication required");
    }

    @ParameterizedTest
    @CsvSource({"INVALID_PURCHASE,400", "PURCHASES_NOT_AVAILABLE,403", "PURCHASE_NOT_FOUND,404",
            "PAYMENT_ALREADY_USED,409"})
    void aRefusedPurchaseSendsItsReason(CreditPurchaseException.Reason reason, int status) {
        var response = controller.handleCreditPurchaseException(
                new CreditPurchaseException(reason, "why"), httpServletRequest);

        assertThat(response.getStatusCode().value()).isEqualTo(status);
        assertThat(response.getBody().getStatus()).isEqualTo(status);
        assertThat(response.getBody().getError()).isEqualTo(reason.name());
    }

    @Test
    void aReusedPaymentIsAConflict() {
        CreditPurchaseException reused = new PaymentAlreadyUsedException();

        assertThat(controller.handleCreditPurchaseException(reused, httpServletRequest).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
    }
}
