// File: CookbookExceptionHandler.java
package net.shamansoft.cookbook;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.shamansoft.cookbook.aot.JsonBindingHints;
import net.shamansoft.cookbook.dto.ErrorResponse;
import net.shamansoft.cookbook.entitlement.CreditPurchaseException;
import net.shamansoft.cookbook.entitlement.EntitlementAuthException;
import net.shamansoft.cookbook.entitlement.EntitlementException;
import net.shamansoft.cookbook.entitlement.EntitlementResult;
import net.shamansoft.cookbook.entitlement.dto.QuotaErrorResponse;
import net.shamansoft.cookbook.exception.DatabaseUnavailableException;
import net.shamansoft.cookbook.exception.ExtractionFailedException;
import net.shamansoft.cookbook.exception.GoogleDriveException;
import net.shamansoft.cookbook.exception.InvalidRecipeFormatException;
import net.shamansoft.cookbook.exception.InvalidRecipeUpdateException;
import net.shamansoft.cookbook.exception.InvalidUrlException;
import net.shamansoft.cookbook.exception.RecipeNotFoundException;
import net.shamansoft.cookbook.exception.StorageNotConnectedException;
import net.shamansoft.cookbook.exception.UrlFetchException;
import net.shamansoft.cookbook.exception.UserNotFoundException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import javax.naming.AuthenticationException;
import java.io.IOException;
import java.util.List;
import java.util.stream.Collectors;

// Spring AOT registers ErrorResponse and QuotaErrorResponse from the handler return types.
// These entries keep the all-member registrations the old reflect-config.json had.
@JsonBindingHints({QuotaErrorResponse.class, Instant.class})
@ControllerAdvice
@Slf4j
@RequiredArgsConstructor
public class CookbookExceptionHandler {

    private final Clock clock;

    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    @ExceptionHandler(UrlFetchException.class)
    public ResponseEntity<ErrorResponse> handleUrlFetchException(UrlFetchException e, HttpServletRequest request) {
        log.warn("URL fetch failed for request {}: {}", request.getRequestURI(), e.getMessage());
        ErrorResponse errorResponse = new ErrorResponse(
                HttpStatus.UNPROCESSABLE_ENTITY.value(),
                "URL Not Accessible",
                e.getMessage(),
                request.getRequestURI()
        );
        return new ResponseEntity<>(errorResponse, HttpStatus.UNPROCESSABLE_ENTITY);
    }

    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    @ExceptionHandler(ExtractionFailedException.class)
    public ResponseEntity<ErrorResponse> handleExtractionFailedException(ExtractionFailedException e,
                                                                  HttpServletRequest request) {
        log.warn("Recipe extraction failed for request {}: {}", request.getRequestURI(), e.getMessage());
        ErrorResponse errorResponse = new ErrorResponse(
                HttpStatus.UNPROCESSABLE_ENTITY.value(),
                "Recipe Extraction Failed",
                e.getMessage(),
                request.getRequestURI()
        );
        return new ResponseEntity<>(errorResponse, HttpStatus.UNPROCESSABLE_ENTITY);
    }

    @ResponseStatus(HttpStatus.BAD_REQUEST)
    @ExceptionHandler(IOException.class)
    public ResponseEntity<ErrorResponse> handleIOException(IOException e, HttpServletRequest request) {
        log.error("IO error processing request {}: {}", request.getRequestURI(), e.getMessage(), e);
        ErrorResponse errorResponse = new ErrorResponse(
                HttpStatus.BAD_REQUEST.value(),
                "IO Error",
                e.getMessage(),
                request.getRequestURI()
        );
        return new ResponseEntity<>(errorResponse, HttpStatus.BAD_REQUEST);
    }

    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<ErrorResponse> handleAuthException(AuthenticationException e, HttpServletRequest request) {
        log.error("Auth Exception occurred: {}", e.getMessage(), e);
        ErrorResponse errorResponse = new ErrorResponse(
                HttpStatus.UNAUTHORIZED.value(),
                "Authentication Error",
                e.getMessage(),
                request.getRequestURI()
        );
        return new ResponseEntity<>(errorResponse, HttpStatus.UNAUTHORIZED);
    }

    @ResponseStatus(HttpStatus.BAD_REQUEST)
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidationException(MethodArgumentNotValidException ex, HttpServletRequest request) {
        log.error("Validation error: {}", ex.getMessage());

        List<ErrorResponse.ValidationError> validationErrors = ex.getBindingResult().getFieldErrors()
                .stream()
                .map(error -> new ErrorResponse.ValidationError(error.getField(), error.getDefaultMessage()))
                .collect(Collectors.toList());

        ErrorResponse errorResponse = new ErrorResponse(
                HttpStatus.BAD_REQUEST.value(),
                "Validation Error",
                "Request validation failed",
                request.getRequestURI()
        );
        errorResponse.setValidationErrors(validationErrors);
        return new ResponseEntity<>(errorResponse, HttpStatus.BAD_REQUEST);
    }

    @ResponseStatus(HttpStatus.BAD_REQUEST)
    @ExceptionHandler(InvalidRecipeUpdateException.class)
    public ResponseEntity<ErrorResponse> handleInvalidRecipeUpdate(InvalidRecipeUpdateException e, HttpServletRequest request) {
        log.warn("Invalid recipe update {}: {}", request.getRequestURI(), e.getMessage());
        ErrorResponse errorResponse = new ErrorResponse(
                HttpStatus.BAD_REQUEST.value(),
                "Validation Error",
                e.getMessage(),
                request.getRequestURI()
        );
        return new ResponseEntity<>(errorResponse, HttpStatus.BAD_REQUEST);
    }

    @ResponseStatus(HttpStatus.BAD_REQUEST)
    @ExceptionHandler(InvalidUrlException.class)
    public ResponseEntity<ErrorResponse> handleInvalidUrl(InvalidUrlException e, HttpServletRequest request) {
        log.warn("Invalid page URL {}: {}", request.getRequestURI(), e.getMessage());
        ErrorResponse errorResponse = new ErrorResponse(
                HttpStatus.BAD_REQUEST.value(),
                "Invalid URL",
                e.getMessage(),
                request.getRequestURI()
        );
        return new ResponseEntity<>(errorResponse, HttpStatus.BAD_REQUEST);
    }

    @ResponseStatus(HttpStatus.BAD_REQUEST)
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> handleUnreadableBody(HttpMessageNotReadableException e, HttpServletRequest request) {
        log.warn("Unreadable request body {}: {}", request.getRequestURI(), e.getMessage());
        ErrorResponse errorResponse = new ErrorResponse(
                HttpStatus.BAD_REQUEST.value(),
                "Bad Request",
                "Malformed request body",
                request.getRequestURI()
        );
        return new ResponseEntity<>(errorResponse, HttpStatus.BAD_REQUEST);
    }

    /**
     * Handle EntitlementAuthException thrown by EntitlementAspect when userId is absent.
     * This means an unauthenticated request slipped past FirebaseAuthFilter — return 401.
     */
    @ExceptionHandler(EntitlementAuthException.class)
    public ResponseEntity<ErrorResponse> handleEntitlementAuthException(EntitlementAuthException e, HttpServletRequest request) {
        log.warn("Unauthenticated request reached protected method {}: {}", request.getRequestURI(), e.getMessage());
        ErrorResponse errorResponse = new ErrorResponse(
                HttpStatus.UNAUTHORIZED.value(),
                "Unauthorized",
                "Authentication required",
                request.getRequestURI()
        );
        return new ResponseEntity<>(errorResponse, HttpStatus.UNAUTHORIZED);
    }

    /** An unknown path is the caller's mistake: a 500 here would let any scanner trip the 5xx alert. */
    @ResponseStatus(HttpStatus.NOT_FOUND)
    @ExceptionHandler(NoResourceFoundException.class)
    public ResponseEntity<ErrorResponse> handleNoResourceFound(NoResourceFoundException e, HttpServletRequest request) {
        log.info("Unknown path: {} {}", request.getMethod(), request.getRequestURI());
        return new ResponseEntity<>(new ErrorResponse(
                HttpStatus.NOT_FOUND.value(),
                "Not Found",
                "No such endpoint.",
                request.getRequestURI()
        ), HttpStatus.NOT_FOUND);
    }

    @ResponseStatus(HttpStatus.METHOD_NOT_ALLOWED)
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ErrorResponse> handleMethodNotSupported(HttpRequestMethodNotSupportedException e,
                                                                  HttpServletRequest request) {
        log.info("Method not allowed: {} {}", request.getMethod(), request.getRequestURI());
        return new ResponseEntity<>(new ErrorResponse(
                HttpStatus.METHOD_NOT_ALLOWED.value(),
                "Method Not Allowed",
                "This endpoint does not support " + e.getMethod() + ".",
                request.getRequestURI()
        ), e.getHeaders(), HttpStatus.METHOD_NOT_ALLOWED);
    }

    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleGeneralException(Exception e, HttpServletRequest request) {
        log.error("Unexpected error occurred: {}", e.getMessage(), e);
        ErrorResponse errorResponse = new ErrorResponse(
                HttpStatus.INTERNAL_SERVER_ERROR.value(),
                "Internal Server Error",
                "An unexpected error occurred. Please try again later.",
                request.getRequestURI()
        );
        return new ResponseEntity<>(errorResponse, HttpStatus.INTERNAL_SERVER_ERROR);
    }

    /**
     * Handle StorageNotConnectedException - user must connect storage first.
     * HTTP 428 Precondition Required: The server requires the user to connect storage
     * before they can save recipes.
     */
    @ResponseStatus(HttpStatus.PRECONDITION_REQUIRED)
    @ExceptionHandler(StorageNotConnectedException.class)
    public ResponseEntity<ErrorResponse> handleStorageNotConnected(
            StorageNotConnectedException e,
            HttpServletRequest request) {

        log.warn("Storage not connected: {}", e.getMessage());

        ErrorResponse errorResponse = new ErrorResponse(
                428,  // HTTP 428 Precondition Required
                "Storage Not Connected",
                e.getMessage(),
                request.getRequestURI()
        );

        return new ResponseEntity<>(errorResponse, HttpStatus.PRECONDITION_REQUIRED);
    }

    /**
     * Handle UserNotFoundException - user profile doesn't exist in Firestore.
     * This typically indicates a user authenticated with Firebase but hasn't
     * been properly initialized in the database.
     * <p>
     * HTTP 404 Not Found is appropriate here - the user resource doesn't exist.
     */
    @ResponseStatus(HttpStatus.NOT_FOUND)
    @ExceptionHandler(UserNotFoundException.class)
    public ResponseEntity<ErrorResponse> handleUserNotFound(
            UserNotFoundException e,
            HttpServletRequest request) {

        log.error("User not found: {}", e.getMessage());

        ErrorResponse errorResponse = new ErrorResponse(
                HttpStatus.NOT_FOUND.value(),
                "User Not Found",
                e.getMessage(),
                request.getRequestURI()
        );

        return new ResponseEntity<>(errorResponse, HttpStatus.NOT_FOUND);
    }

    /**
     * Handle DatabaseUnavailableException - Firestore connectivity issues.
     * HTTP 503 Service Unavailable: The database is temporarily unavailable.
     */
    @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE)
    @ExceptionHandler(DatabaseUnavailableException.class)
    public ResponseEntity<ErrorResponse> handleDatabaseUnavailable(
            DatabaseUnavailableException e,
            HttpServletRequest request) {

        log.error("Database unavailable: {}", e.getMessage(), e);

        ErrorResponse errorResponse = new ErrorResponse(
                HttpStatus.SERVICE_UNAVAILABLE.value(),
                "Service Unavailable",
                "Database temporarily unavailable. Please try again later.",
                request.getRequestURI()
        );

        return new ResponseEntity<>(errorResponse, HttpStatus.SERVICE_UNAVAILABLE);
    }

    /**
     * Handle RecipeNotFoundException - recipe file not found in Google Drive.
     * This may indicate the file was deleted or the user lacks permission.
     * HTTP 404 Not Found is appropriate here.
     */
    @ResponseStatus(HttpStatus.NOT_FOUND)
    @ExceptionHandler(RecipeNotFoundException.class)
    public ResponseEntity<ErrorResponse> handleRecipeNotFound(
            RecipeNotFoundException e,
            HttpServletRequest request) {

        log.warn("Recipe not found: {}", e.getMessage());

        ErrorResponse errorResponse = new ErrorResponse(
                HttpStatus.NOT_FOUND.value(),
                "Recipe Not Found",
                e.getMessage(),
                request.getRequestURI()
        );

        return new ResponseEntity<>(errorResponse, HttpStatus.NOT_FOUND);
    }

    /**
     * Handle InvalidRecipeFormatException - recipe YAML file is malformed.
     * HTTP 422 Unprocessable Entity: The server understands the content type
     * but was unable to process the contained instructions (invalid YAML).
     */
    @ResponseStatus(HttpStatus.UNPROCESSABLE_ENTITY)
    @ExceptionHandler(InvalidRecipeFormatException.class)
    public ResponseEntity<ErrorResponse> handleInvalidRecipeFormat(
            InvalidRecipeFormatException e,
            HttpServletRequest request) {

        log.error("Invalid recipe format: {}", e.getMessage());

        ErrorResponse errorResponse = new ErrorResponse(
                HttpStatus.UNPROCESSABLE_ENTITY.value(),
                "Invalid Recipe Format",
                "Recipe YAML is malformed: " + e.getMessage(),
                request.getRequestURI()
        );

        return new ResponseEntity<>(errorResponse, HttpStatus.UNPROCESSABLE_ENTITY);
    }

    /**
     * Handle GoogleDriveException - Google Drive API operation failures.
     * HTTP 502 Bad Gateway: The upstream Google Drive service is unavailable or returned an error.
     * This indicates an issue with the external Google Drive API, not with our application.
     */
    @ResponseStatus(HttpStatus.BAD_GATEWAY)
    @ExceptionHandler(GoogleDriveException.class)
    public ResponseEntity<ErrorResponse> handleGoogleDriveException(
            GoogleDriveException e,
            HttpServletRequest request) {

        log.error("Google Drive error: {}", e.getMessage(), e);

        ErrorResponse errorResponse = new ErrorResponse(
                HttpStatus.BAD_GATEWAY.value(),
                "Google Drive Error",
                "Failed to access Google Drive: " + e.getMessage(),
                request.getRequestURI()
        );

        return new ResponseEntity<>(errorResponse, HttpStatus.BAD_GATEWAY);
    }

    /** The {@code error} field is the reason, so that the app can tell the cases apart. */
    @ExceptionHandler(CreditPurchaseException.class)
    public ResponseEntity<ErrorResponse> handleCreditPurchaseException(
            CreditPurchaseException e,
            HttpServletRequest request) {

        HttpStatus status = switch (e.reason()) {
            case INVALID_PURCHASE -> HttpStatus.BAD_REQUEST;
            case PURCHASES_NOT_AVAILABLE -> HttpStatus.FORBIDDEN;
            case PURCHASE_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case PAYMENT_ALREADY_USED -> HttpStatus.CONFLICT;
        };
        log.warn("Credit purchase request {} refused: {}", request.getRequestURI(), e.reason());
        return new ResponseEntity<>(new ErrorResponse(status.value(), e.reason().name(), e.getMessage(),
                request.getRequestURI()), status);
    }

    /**
     * Handle EntitlementException — quota exhausted for FREE tier.
     * HTTP 429 Too Many Requests (RFC 6585): quota-based rate limiting.
     * Includes Retry-After header when the reset time is known.
     */
    @ExceptionHandler(EntitlementException.class)
    public ResponseEntity<QuotaErrorResponse> handleEntitlementException(
            EntitlementException e,
            HttpServletRequest request) {

        EntitlementResult result = e.getResult();
        log.warn("Quota exceeded for request {}: outcome={}", request.getRequestURI(), result.outcome());

        QuotaErrorResponse body = new QuotaErrorResponse(
                "QUOTA_EXCEEDED",
                result.remainingQuota(),
                result.remainingCredits(),
                result.resetsAt()
        );

        HttpHeaders headers = new HttpHeaders();
        if (result.resetsAt() != null) {
            long seconds = Duration.between(clock.instant(), result.resetsAt()).getSeconds();
            headers.add(HttpHeaders.RETRY_AFTER, String.valueOf(Math.max(0, seconds)));
        }

        return new ResponseEntity<>(body, headers, HttpStatus.TOO_MANY_REQUESTS);
    }
}