package net.shamansoft.cookbook.security;

import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseAuthException;
import com.google.firebase.auth.FirebaseToken;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import net.shamansoft.cookbook.entitlement.UserTier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class FirebaseAuthFilterTest {

    @Mock
    private FirebaseAuth firebaseAuth;

    @Mock
    private HttpServletRequest request;

    @Mock
    private HttpServletResponse response;

    @Mock
    private FilterChain filterChain;

    @Mock
    private FirebaseToken firebaseToken;

    private static final String TEST_SUFFIX = "@test.example.com";

    private FirebaseAuthFilter filter;
    private StringWriter responseWriter;

    @BeforeEach
    void setUp() {
        filter = new FirebaseAuthFilter(firebaseAuth, TEST_SUFFIX);
        responseWriter = new StringWriter();
        // Verified by default; the email verification tests below override this
        lenient().when(firebaseToken.isEmailVerified()).thenReturn(true);
    }

    private void setupResponseWriter() throws IOException {
        when(response.getWriter()).thenReturn(new PrintWriter(responseWriter));
    }

    @Test
    void testExtendsOncePerRequestFilter() {
        // Verify that FirebaseAuthFilter extends OncePerRequestFilter
        assertInstanceOf(OncePerRequestFilter.class, filter, "FirebaseAuthFilter should extend OncePerRequestFilter");
    }

    @Test
    void testPublicPath_RootPath_AllowsAccess() throws ServletException, IOException, FirebaseAuthException {
        // Given: request to root path
        when(request.getRequestURI()).thenReturn("/");

        // When: filter processes request
        filter.doFilterInternal(request, response, filterChain);

        // Then: request passes through without auth check
        verify(filterChain).doFilter(request, response);
        verify(firebaseAuth, never()).verifyIdToken(anyString());
    }

    @Test
    void testPublicPath_ActuatorPath_AllowsAccess() throws ServletException, IOException, FirebaseAuthException {
        // Given: request to actuator path
        when(request.getRequestURI()).thenReturn("/actuator");

        // When: filter processes request
        filter.doFilterInternal(request, response, filterChain);

        // Then: request passes through without auth check
        verify(filterChain).doFilter(request, response);
        verify(firebaseAuth, never()).verifyIdToken(anyString());
    }

    @Test
    void testPublicPath_ActuatorHealthPath_AllowsAccess() throws ServletException, IOException, FirebaseAuthException {
        // Given: request to actuator health endpoint
        when(request.getRequestURI()).thenReturn("/actuator/health");

        // When: filter processes request
        filter.doFilterInternal(request, response, filterChain);

        // Then: request passes through without auth check
        verify(filterChain).doFilter(request, response);
        verify(firebaseAuth, never()).verifyIdToken(anyString());
    }

    @Test
    void testPublicPath_ActuatorInfoPath_AllowsAccess() throws ServletException, IOException, FirebaseAuthException {
        // Given: request to actuator info endpoint
        when(request.getRequestURI()).thenReturn("/actuator/info");

        // When: filter processes request
        filter.doFilterInternal(request, response, filterChain);

        // Then: request passes through without auth check
        verify(filterChain).doFilter(request, response);
        verify(firebaseAuth, never()).verifyIdToken(anyString());
    }

    @Test
    void testProtectedPath_NoAuthHeader_Returns401() throws ServletException, IOException {
        // Given: protected path without auth header
        setupResponseWriter();
        when(request.getRequestURI()).thenReturn("/v1/recipes");
        when(request.getHeader("Authorization")).thenReturn(null);

        // When: filter processes request
        filter.doFilterInternal(request, response, filterChain);

        // Then: returns 401 Unauthorized
        verify(response).setStatus(401);
        verify(response).setContentType("application/json");
        verify(filterChain, never()).doFilter(request, response);
        assertTrue(responseWriter.toString().contains("No authorization token"));
    }

    @Test
    void testProtectedPath_InvalidAuthHeader_Returns401() throws ServletException, IOException {
        // Given: protected path with invalid auth header (not Bearer)
        setupResponseWriter();
        when(request.getRequestURI()).thenReturn("/v1/recipes");
        when(request.getHeader("Authorization")).thenReturn("Basic abc123");

        // When: filter processes request
        filter.doFilterInternal(request, response, filterChain);

        // Then: returns 401 Unauthorized
        verify(response).setStatus(401);
        verify(response).setContentType("application/json");
        verify(filterChain, never()).doFilter(request, response);
        assertTrue(responseWriter.toString().contains("No authorization token"));
    }

    @Test
    void testProtectedPath_ValidToken_AllowsAccess() throws ServletException, IOException, FirebaseAuthException {
        // Given: protected path with valid token
        when(request.getRequestURI()).thenReturn("/v1/recipes");
        when(request.getHeader("Authorization")).thenReturn("Bearer valid-token-123");
        when(firebaseToken.getUid()).thenReturn("user-123");
        when(firebaseToken.getEmail()).thenReturn("user@example.com");
        when(firebaseAuth.verifyIdToken("valid-token-123")).thenReturn(firebaseToken);

        // When: filter processes request
        filter.doFilterInternal(request, response, filterChain);

        // Then: request passes through and user info is set
        verify(firebaseAuth).verifyIdToken("valid-token-123");
        verify(request).setAttribute("userId", "user-123");
        verify(request).setAttribute("userEmail", "user@example.com");
        verify(filterChain).doFilter(request, response);
    }

    @Test
    void testProtectedPath_InvalidToken_Returns401() throws ServletException, IOException, FirebaseAuthException {
        // Given: protected path with invalid token
        setupResponseWriter();
        when(request.getRequestURI()).thenReturn("/v1/recipes");
        when(request.getHeader("Authorization")).thenReturn("Bearer invalid-token");
        FirebaseAuthException exception = mock(FirebaseAuthException.class);
        when(exception.getMessage()).thenReturn("Invalid token");
        when(firebaseAuth.verifyIdToken("invalid-token")).thenThrow(exception);

        // When: filter processes request
        filter.doFilterInternal(request, response, filterChain);

        // Then: returns 401 Unauthorized
        verify(response).setStatus(401);
        verify(response).setContentType("application/json");
        verify(filterChain, never()).doFilter(request, response);
        assertTrue(responseWriter.toString().contains("Invalid token"));
    }

    @Test
    void testProtectedPath_ExpiredToken_Returns401() throws ServletException, IOException, FirebaseAuthException {
        // Given: protected path with expired token
        setupResponseWriter();
        when(request.getRequestURI()).thenReturn("/v1/recipes");
        when(request.getHeader("Authorization")).thenReturn("Bearer expired-token");
        FirebaseAuthException exception = mock(FirebaseAuthException.class);
        when(exception.getMessage()).thenReturn("Token expired");
        when(firebaseAuth.verifyIdToken("expired-token")).thenThrow(exception);

        // When: filter processes request
        filter.doFilterInternal(request, response, filterChain);

        // Then: returns 401 Unauthorized
        verify(response).setStatus(401);
        verify(response).setContentType("application/json");
        verify(filterChain, never()).doFilter(request, response);
        assertTrue(responseWriter.toString().contains("Invalid token"));
    }

    @Test
    void testProtectedPath_FirebaseAuthNotConfigured_Returns503() throws ServletException, IOException {
        // Given: FirebaseAuth is null (not configured)
        setupResponseWriter();
        filter = new FirebaseAuthFilter(null, TEST_SUFFIX);
        when(request.getRequestURI()).thenReturn("/v1/recipes");

        // When: filter processes request
        filter.doFilterInternal(request, response, filterChain);

        // Then: returns 503 Service Unavailable
        verify(response).setStatus(503);
        verify(response).setContentType("application/json");
        verify(filterChain, never()).doFilter(request, response);
        assertTrue(responseWriter.toString().contains("Authentication service unavailable"));
    }

    @Test
    void testProtectedPath_MultipleRequests_EachValidated() throws ServletException, IOException, FirebaseAuthException {
        // Given: multiple requests to protected path
        setupResponseWriter();
        when(request.getRequestURI()).thenReturn("/v1/recipes/123");
        when(request.getHeader("Authorization")).thenReturn("Bearer token-1");
        when(firebaseToken.getUid()).thenReturn("user-1");
        when(firebaseToken.getEmail()).thenReturn("user1@example.com");
        when(firebaseAuth.verifyIdToken("token-1")).thenReturn(firebaseToken);

        // When: first request
        filter.doFilterInternal(request, response, filterChain);

        // Then: first request passes
        verify(firebaseAuth).verifyIdToken("token-1");
        verify(filterChain).doFilter(request, response);

        // Given: second request with different token
        reset(request, response, filterChain, firebaseAuth, firebaseToken);
        when(request.getRequestURI()).thenReturn("/v1/recipes/456");
        when(request.getHeader("Authorization")).thenReturn("Bearer token-2");
        when(firebaseToken.getUid()).thenReturn("user-2");
        when(firebaseToken.getEmail()).thenReturn("user2@example.com");
        when(firebaseToken.isEmailVerified()).thenReturn(true);
        when(firebaseAuth.verifyIdToken("token-2")).thenReturn(firebaseToken);

        // When: second request
        filter.doFilterInternal(request, response, filterChain);

        // Then: second request also passes with its own token
        verify(firebaseAuth).verifyIdToken("token-2");
        verify(request).setAttribute("userId", "user-2");
        verify(request).setAttribute("userEmail", "user2@example.com");
        verify(filterChain).doFilter(request, response);
    }

    @Test
    void testProtectedPath_TokenWithoutBearerPrefix_Returns401() throws ServletException, IOException {
        // Given: auth header without "Bearer " prefix
        setupResponseWriter();
        when(request.getRequestURI()).thenReturn("/v1/recipes");
        when(request.getHeader("Authorization")).thenReturn("token-without-bearer");

        // When: filter processes request
        filter.doFilterInternal(request, response, filterChain);

        // Then: returns 401 Unauthorized
        verify(response).setStatus(401);
        verify(response).setContentType("application/json");
        verify(filterChain, never()).doFilter(request, response);
        assertTrue(responseWriter.toString().contains("No authorization token"));
    }

    @Test
    void testTierClaim_present_valid_setsUserTierAttribute() throws ServletException, IOException, FirebaseAuthException {
        // Given: token with valid tier claim
        when(request.getRequestURI()).thenReturn("/v1/recipes");
        when(request.getHeader("Authorization")).thenReturn("Bearer valid-token");
        when(firebaseToken.getUid()).thenReturn("user-123");
        when(firebaseToken.getEmail()).thenReturn("user@example.com");
        when(firebaseToken.getClaims()).thenReturn(Map.of("tier", "PRO"));
        when(firebaseAuth.verifyIdToken("valid-token")).thenReturn(firebaseToken);

        // When
        filter.doFilterInternal(request, response, filterChain);

        // Then: userTier attribute is set
        verify(request).setAttribute("userTier", UserTier.PRO);
        verify(filterChain).doFilter(request, response);
    }

    @Test
    void testTierClaim_absent_userTierAttributeNotSet() throws ServletException, IOException, FirebaseAuthException {
        // Given: token with no tier claim
        when(request.getRequestURI()).thenReturn("/v1/recipes");
        when(request.getHeader("Authorization")).thenReturn("Bearer valid-token");
        when(firebaseToken.getUid()).thenReturn("user-123");
        when(firebaseToken.getEmail()).thenReturn("user@example.com");
        when(firebaseToken.getClaims()).thenReturn(Map.of());
        when(firebaseAuth.verifyIdToken("valid-token")).thenReturn(firebaseToken);

        // When
        filter.doFilterInternal(request, response, filterChain);

        // Then: userTier attribute is NOT set
        verify(request, never()).setAttribute(org.mockito.ArgumentMatchers.eq("userTier"),
                org.mockito.ArgumentMatchers.any());
        verify(filterChain).doFilter(request, response);
    }

    @Test
    void testTierClaim_invalidString_logsWarnAndAttributeNotSet() throws ServletException, IOException, FirebaseAuthException {
        // Given: token with invalid tier claim string
        when(request.getRequestURI()).thenReturn("/v1/recipes");
        when(request.getHeader("Authorization")).thenReturn("Bearer valid-token");
        when(firebaseToken.getUid()).thenReturn("user-123");
        when(firebaseToken.getEmail()).thenReturn("user@example.com");
        when(firebaseToken.getClaims()).thenReturn(Map.of("tier", "UNKNOWN_TIER"));
        when(firebaseAuth.verifyIdToken("valid-token")).thenReturn(firebaseToken);

        // When
        filter.doFilterInternal(request, response, filterChain);

        // Then: userTier attribute is NOT set (invalid value logged and skipped)
        verify(request, never()).setAttribute(org.mockito.ArgumentMatchers.eq("userTier"),
                org.mockito.ArgumentMatchers.any());
        verify(filterChain).doFilter(request, response);
    }

    @Test
    void testProtectedPath_EmptyBearerToken_Returns401() throws ServletException, IOException, FirebaseAuthException {
        // Given: empty Bearer token
        setupResponseWriter();
        when(request.getRequestURI()).thenReturn("/v1/recipes");
        when(request.getHeader("Authorization")).thenReturn("Bearer ");
        FirebaseAuthException exception = mock(FirebaseAuthException.class);
        when(exception.getMessage()).thenReturn("Empty token");
        when(firebaseAuth.verifyIdToken("")).thenThrow(exception);

        // When: filter processes request
        filter.doFilterInternal(request, response, filterChain);

        // Then: returns 401 Unauthorized
        verify(response).setStatus(401);
        verify(response).setContentType("application/json");
        verify(filterChain, never()).doFilter(request, response);
        assertTrue(responseWriter.toString().contains("Invalid token"));
    }

    @Test
    void testProtectedPath_ValidTokenWithUserInfo_StoresAttributes() throws ServletException, IOException, FirebaseAuthException {
        // Given: valid token with user information
        when(request.getRequestURI()).thenReturn("/v1/recipes");
        when(request.getHeader("Authorization")).thenReturn("Bearer valid-token");
        when(firebaseToken.getUid()).thenReturn("abc123");
        when(firebaseToken.getEmail()).thenReturn("test@example.com");
        when(firebaseAuth.verifyIdToken("valid-token")).thenReturn(firebaseToken);

        // When: filter processes request
        filter.doFilterInternal(request, response, filterChain);

        // Then: user attributes are stored in request
        verify(request).setAttribute("userId", "abc123");
        verify(request).setAttribute("userEmail", "test@example.com");
        verify(filterChain).doFilter(request, response);
    }

    @Test
    void testPublicPath_DebugPath_AllowsAccess() throws ServletException, IOException, FirebaseAuthException {
        // Given: request to debug path
        when(request.getRequestURI()).thenReturn("/debug");

        // When: filter processes request
        filter.doFilterInternal(request, response, filterChain);

        // Then: request passes through without auth check
        verify(filterChain).doFilter(request, response);
        verify(firebaseAuth, never()).verifyIdToken(anyString());
    }

    @Test
    void testPublicPath_DebugSubPath_AllowsAccess() throws ServletException, IOException, FirebaseAuthException {
        // Given: request to debug sub-path
        when(request.getRequestURI()).thenReturn("/debug/stats");

        // When: filter processes request
        filter.doFilterInternal(request, response, filterChain);

        // Then: request passes through without auth check
        verify(filterChain).doFilter(request, response);
        verify(firebaseAuth, never()).verifyIdToken(anyString());
    }

    @Test
    void testProtectedPath_SimilarToPublicPathButNotMatch_RequiresAuth() throws ServletException, IOException {
        // Given: path similar to /debug but not matching
        setupResponseWriter();
        when(request.getRequestURI()).thenReturn("/debug-tools");
        when(request.getHeader("Authorization")).thenReturn(null);

        // When: filter processes request
        filter.doFilterInternal(request, response, filterChain);

        // Then: returns 401 (protected path)
        verify(response).setStatus(401);
        verify(filterChain, never()).doFilter(request, response);
    }

    @Test
    void testTierClaim_nullClaims_userTierAttributeNotSet() throws ServletException, IOException, FirebaseAuthException {
        // Given: token with null claims map
        when(request.getRequestURI()).thenReturn("/v1/recipes");
        when(request.getHeader("Authorization")).thenReturn("Bearer valid-token");
        when(firebaseToken.getUid()).thenReturn("user-123");
        when(firebaseToken.getEmail()).thenReturn("user@example.com");
        when(firebaseToken.getClaims()).thenReturn(null);
        when(firebaseAuth.verifyIdToken("valid-token")).thenReturn(firebaseToken);

        // When
        filter.doFilterInternal(request, response, filterChain);

        // Then: userTier attribute is NOT set (claims are null)
        verify(request, never()).setAttribute(org.mockito.ArgumentMatchers.eq("userTier"),
                org.mockito.ArgumentMatchers.any());
        verify(filterChain).doFilter(request, response);
    }

    @Test
    void testTierClaim_enterpriseTier_setsUserTierAttribute() throws ServletException, IOException, FirebaseAuthException {
        // Given: token with ENTERPRISE tier claim
        when(request.getRequestURI()).thenReturn("/v1/recipes");
        when(request.getHeader("Authorization")).thenReturn("Bearer valid-token");
        when(firebaseToken.getUid()).thenReturn("user-456");
        when(firebaseToken.getEmail()).thenReturn("enterprise@example.com");
        when(firebaseToken.getClaims()).thenReturn(Map.of("tier", "ENTERPRISE"));
        when(firebaseAuth.verifyIdToken("valid-token")).thenReturn(firebaseToken);

        // When
        filter.doFilterInternal(request, response, filterChain);

        // Then: userTier is set to ENTERPRISE
        verify(request).setAttribute("userTier", UserTier.ENTERPRISE);
        verify(filterChain).doFilter(request, response);
    }

    @Test
    void testUnverifiedEmail_RecipesPath_Returns403() throws ServletException, IOException, FirebaseAuthException {
        // Given: valid token whose email has not been verified
        setupResponseWriter();
        when(request.getRequestURI()).thenReturn("/v1/recipes");
        when(request.getHeader("Authorization")).thenReturn("Bearer valid-token");
        when(firebaseToken.getUid()).thenReturn("user-123");
        when(firebaseToken.isEmailVerified()).thenReturn(false);
        when(firebaseAuth.verifyIdToken("valid-token")).thenReturn(firebaseToken);

        // When
        filter.doFilterInternal(request, response, filterChain);

        // Then: rejected with a code clients can recognise, and no identity is passed on
        verify(response).setStatus(403);
        verify(response).setContentType("application/json");
        verify(filterChain, never()).doFilter(request, response);
        verify(request, never()).setAttribute(org.mockito.ArgumentMatchers.eq("userId"),
                org.mockito.ArgumentMatchers.any());
        assertTrue(responseWriter.toString().contains("email_not_verified"));
    }

    @Test
    void testUnverifiedEmail_StoragePath_Returns403() throws ServletException, IOException, FirebaseAuthException {
        // Given: an unverified user trying to connect storage
        setupResponseWriter();
        when(request.getRequestURI()).thenReturn("/v1/storage/status");
        when(request.getHeader("Authorization")).thenReturn("Bearer valid-token");
        when(firebaseToken.getUid()).thenReturn("user-123");
        when(firebaseToken.isEmailVerified()).thenReturn(false);
        when(firebaseAuth.verifyIdToken("valid-token")).thenReturn(firebaseToken);

        // When
        filter.doFilterInternal(request, response, filterChain);

        // Then
        verify(response).setStatus(403);
        verify(filterChain, never()).doFilter(request, response);
    }

    @Test
    void testUnverifiedEmail_ProfilePath_AllowsAccess() throws ServletException, IOException, FirebaseAuthException {
        // Given: registration saves the profile before the user can verify
        when(request.getRequestURI()).thenReturn("/v1/user/profile");
        when(request.getHeader("Authorization")).thenReturn("Bearer valid-token");
        when(firebaseToken.getUid()).thenReturn("user-123");
        when(firebaseToken.getEmail()).thenReturn("user@example.com");
        when(firebaseToken.isEmailVerified()).thenReturn(false);
        when(firebaseAuth.verifyIdToken("valid-token")).thenReturn(firebaseToken);

        // When
        filter.doFilterInternal(request, response, filterChain);

        // Then
        verify(request).setAttribute("userId", "user-123");
        verify(filterChain).doFilter(request, response);
    }

    @Test
    void testUnverifiedEmail_PathExtendingProfile_Returns403() throws ServletException, IOException, FirebaseAuthException {
        // Given: the exemption must match the profile path exactly
        setupResponseWriter();
        when(request.getRequestURI()).thenReturn("/v1/user/profile/extra");
        when(request.getHeader("Authorization")).thenReturn("Bearer valid-token");
        when(firebaseToken.getUid()).thenReturn("user-123");
        when(firebaseToken.isEmailVerified()).thenReturn(false);
        when(firebaseAuth.verifyIdToken("valid-token")).thenReturn(firebaseToken);

        // When
        filter.doFilterInternal(request, response, filterChain);

        // Then
        verify(response).setStatus(403);
        verify(filterChain, never()).doFilter(request, response);
    }

    @ParameterizedTest
    @ValueSource(strings = {"qa@test.example.com", "QA@Test.Example.COM"})
    void testUnverifiedEmail_TestDomain_AllowsAccess(String email)
            throws ServletException, IOException, FirebaseAuthException {
        // Given: an unverified account on the test domain
        when(request.getRequestURI()).thenReturn("/v1/recipes");
        when(request.getHeader("Authorization")).thenReturn("Bearer valid-token");
        when(firebaseToken.getUid()).thenReturn("user-123");
        when(firebaseToken.getEmail()).thenReturn(email);
        when(firebaseToken.isEmailVerified()).thenReturn(false);
        when(firebaseAuth.verifyIdToken("valid-token")).thenReturn(firebaseToken);

        // When
        filter.doFilterInternal(request, response, filterChain);

        // Then
        verify(request).setAttribute("userId", "user-123");
        verify(filterChain).doFilter(request, response);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "qa@nottest.example.com",
            "qa@test.example.com.evil.com",
            "qa@sub.test.example.com",
            "test.example.com@gmail.com",
            "qa@example.com"
    })
    void testUnverifiedEmail_LookalikeOfTestDomain_Returns403(String email)
            throws ServletException, IOException, FirebaseAuthException {
        assertUnverifiedRejected(email);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    void testUnverifiedEmail_SuffixNotConfigured_Returns403(String suffix)
            throws ServletException, IOException, FirebaseAuthException {
        // Given: no test suffix configured, so nothing bypasses verification
        filter = new FirebaseAuthFilter(firebaseAuth, suffix);
        assertUnverifiedRejected("qa@test.example.com");
    }

    @Test
    void testUnverifiedEmail_SuffixWithoutAt_MatchesWholeDomainOnly()
            throws ServletException, IOException, FirebaseAuthException {
        // Given: suffix configured without the leading "@"
        filter = new FirebaseAuthFilter(firebaseAuth, "test.example.com");
        assertUnverifiedRejected("qa@nottest.example.com");
    }

    @Test
    void testUnverifiedEmail_NullSuffix_Returns403()
            throws ServletException, IOException, FirebaseAuthException {
        filter = new FirebaseAuthFilter(firebaseAuth, null);
        assertUnverifiedRejected("qa@test.example.com");
    }

    private void assertUnverifiedRejected(String email)
            throws ServletException, IOException, FirebaseAuthException {
        setupResponseWriter();
        when(request.getRequestURI()).thenReturn("/v1/recipes");
        when(request.getHeader("Authorization")).thenReturn("Bearer valid-token");
        when(firebaseToken.getUid()).thenReturn("user-123");
        when(firebaseToken.getEmail()).thenReturn(email);
        when(firebaseToken.isEmailVerified()).thenReturn(false);
        when(firebaseAuth.verifyIdToken("valid-token")).thenReturn(firebaseToken);

        filter.doFilterInternal(request, response, filterChain);

        verify(response).setStatus(403);
        verify(filterChain, never()).doFilter(request, response);
    }

    @Test
    void testUnverifiedEmail_SuffixWithoutAt_StillAllowsTestDomain()
            throws ServletException, IOException, FirebaseAuthException {
        filter = new FirebaseAuthFilter(firebaseAuth, " Test.Example.com ");
        when(request.getRequestURI()).thenReturn("/v1/recipes");
        when(request.getHeader("Authorization")).thenReturn("Bearer valid-token");
        when(firebaseToken.getUid()).thenReturn("user-123");
        when(firebaseToken.getEmail()).thenReturn("QA@test.example.com");
        when(firebaseToken.isEmailVerified()).thenReturn(false);
        when(firebaseAuth.verifyIdToken("valid-token")).thenReturn(firebaseToken);

        filter.doFilterInternal(request, response, filterChain);

        verify(filterChain).doFilter(request, response);
    }

    @Test
    void testTierClaim_freeTier_setsUserTierAttribute() throws ServletException, IOException, FirebaseAuthException {
        // Given: token with FREE tier claim
        when(request.getRequestURI()).thenReturn("/v1/recipes");
        when(request.getHeader("Authorization")).thenReturn("Bearer valid-token");
        when(firebaseToken.getUid()).thenReturn("user-789");
        when(firebaseToken.getEmail()).thenReturn("free@example.com");
        when(firebaseToken.getClaims()).thenReturn(Map.of("tier", "FREE"));
        when(firebaseAuth.verifyIdToken("valid-token")).thenReturn(firebaseToken);

        // When
        filter.doFilterInternal(request, response, filterChain);

        // Then: userTier is set to FREE
        verify(request).setAttribute("userTier", UserTier.FREE);
        verify(filterChain).doFilter(request, response);
    }
}
