package net.shamansoft.cookbook;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import com.google.cloud.Timestamp;
import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.Firestore;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseToken;
import net.shamansoft.cookbook.dto.Request;
import net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import net.shamansoft.cookbook.security.TokenEncryptionService;
import net.shamansoft.cookbook.service.UrlKeyService;
import net.shamansoft.cookbook.service.PageKey;
import net.shamansoft.cookbook.support.FirestoreEmulator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Page-level billing of recipe saves end to end: real Spring context, Firestore emulator for billing
 * state, WireMock for Gemini and Google Drive, and a test clock to move across UTC day and month resets.
 * Every test runs as a fresh user, so billing state never leaks between tests.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.main.allow-bean-definition-overriding=true")
@AutoConfigureTestRestTemplate
class RecipeSaveBillingIT {

    private static final String GEMINI = "/models/gemini-3.1-flash-lite:generateContent.*";
    private static final String YAML_PART = "Content-Type: application/x-yaml; charset=UTF-8\r\n\r\n";

    private static final String FIRESTORE_PROJECT = FirestoreEmulator.projectId(RecipeSaveBillingIT.class);
    static final WireMockServer wiremock = new WireMockServer(wireMockConfig().dynamicPort());

    /** The only test user on the fake provider's list. */
    private static final String BUYER = "billing-buyer-" + UUID.randomUUID();

    static final MutableClock CLOCK = new MutableClock();
    static volatile String currentUser = "billing-user";

    @LocalServerPort
    private int port;
    @Autowired
    private TestRestTemplate restTemplate;
    @Autowired
    private Firestore firestore;
    @Autowired
    private UrlKeyService urlKeyService;
    @MockitoSpyBean
    private FirestoreRecipeSaveBilling billingStore;

    private String userId;

    @DynamicPropertySource
    static void configureProperties(DynamicPropertyRegistry registry) {
        if (!wiremock.isRunning()) {
            wiremock.start();
        }
        String wiremockUrl = wiremock.baseUrl();
        registry.add("cookbook.gemini.base-url", () -> wiremockUrl);
        registry.add("cookbook.drive.base-url", () -> wiremockUrl);
        registry.add("cookbook.drive.upload-url", () -> wiremockUrl);
        registry.add("cookbook.drive.auth-url", () -> wiremockUrl);
        registry.add("cookbook.google.oauth-id", () -> "test-client-id");
        registry.add("cookbook.google.oauth-secret", () -> "test-client-secret");
        registry.add("cookbook.gemini.api-key", () -> "test-api-key");
        // Extract on every request, so the test controls each extraction result and time.
        registry.add("recipe.store.enabled", () -> "false");
        registry.add("firestore.enabled", () -> "true");
        registry.add("google.cloud.project-id", () -> FIRESTORE_PROJECT);
        registry.add("firebase.enabled", () -> "false");
        registry.add("entitlement.plans.FREE.RECIPE_EXTRACTION.daily", () -> "2");
        registry.add("entitlement.plans.FREE.RECIPE_EXTRACTION.monthly", () -> "10");
        registry.add("billing.fake-payments.user-ids", () -> "someone-else, " + BUYER);
        registry.add("entitlement.timeouts.join-wait-ms", () -> "1500");
        registry.add("entitlement.timeouts.join-poll-ms", () -> "100");
    }

    @AfterAll
    static void stopWireMock() {
        wiremock.stop();
    }

    @BeforeEach
    void setUp() throws Exception {
        WireMock.configureFor("localhost", wiremock.port());
        WireMock.reset();
        // The default client honours Retry-After on a 429; with the test clock in the future that wait is hours.
        restTemplate.getRestTemplate().setRequestFactory(new SimpleClientHttpRequestFactory());
        signIn("billing-" + UUID.randomUUID());
        geminiReturns(recipeJson("Chocolate Chip Cookies", "Bake for 12 minutes"));
        driveStubs();
    }

    private void signIn(String user) throws Exception {
        userId = user;
        currentUser = user;
        firestore.collection("users").document(userId).set(Map.of(
                "userId", userId,
                "email", "billing@example.com",
                "storage", Map.of(
                        "type", "googleDrive",
                        "connected", true,
                        "accessToken", "encrypted-drive-token",
                        "refreshToken", "encrypted-refresh-token",
                        "expiresAt", Timestamp.ofTimeSecondsAndNanos(4_102_444_800L, 0),
                        "connectedAt", Timestamp.now(),
                        "folderId", "folder-123"))).get();
    }

    // ---- E3 replay ------------------------------------------------------------------------------------

    @Test
    void replaysTheDailyMonthlyAndPurchasedCreditExample() throws Exception {
        // Day 7 ends with 3 of 10 monthly units left.
        window("202703").set(Map.of("count", 7L, "userId", userId)).get();

        at("2027-03-09T08:00:00Z");
        assertCharged(save("https://example.com/day9-a"), "ALLOWED_FREE_QUOTA", "1");
        assertCharged(save("https://example.com/day9-b"), "ALLOWED_FREE_QUOTA", "0");
        assertThat(count("20270309")).isEqualTo(2);
        assertThat(count("202703")).isEqualTo(9);

        ResponseEntity<Map> dailyLimit = save("https://example.com/day9-c");
        assertDenied(dailyLimit, "2027-03-10T00:00:00Z");

        at("2027-03-12T09:00:00Z");
        assertCharged(save("https://example.com/day12-a"), "ALLOWED_FREE_QUOTA", "0");
        assertThat(count("202703")).isEqualTo(10);
        assertDenied(save("https://example.com/day12-b"), "2027-04-01T00:00:00Z");

        // The user buys a pack of five.
        account().set(Map.of("availableCredits", 5L)).get();
        at("2027-03-14T10:00:00Z");
        ResponseEntity<Map> day14 = save("https://example.com/day14");
        assertCharged(day14, "ALLOWED_CREDIT", "0");
        assertThat(day14.getHeaders().getFirst("X-Credits-Remaining")).isEqualTo("4");
        at("2027-03-20T10:00:00Z");
        assertThat(save("https://example.com/day20").getHeaders().getFirst("X-Credits-Remaining")).isEqualTo("3");
        assertThat(count("202703")).isEqualTo(10);

        // Purchased credits carry into the next month, and free quota is used first again.
        at("2027-04-01T00:30:00Z");
        assertThat(balance()).isEqualTo(3);
        assertCharged(save("https://example.com/april"), "ALLOWED_FREE_QUOTA", "1");
        assertThat(count("202704")).isEqualTo(1);
        assertThat(balance()).isEqualTo(3);
        assertThat(ledger()).hasSize(6).allSatisfy(e -> assertThat(e).containsEntry("type", "SPEND")
                .doesNotContainKeys("url", "title", "pageKey"));
        assertThat(reservations()).isZero();
    }

    @Test
    void aMultiRecipePageSpendsOneUnit() throws Exception {
        at("2027-05-03T10:00:00Z");
        geminiReturns(recipeJson("Pancakes", "Fry") + ", " + recipeJson("Syrup", "Boil"));

        ResponseEntity<Map> response = save("https://example.com/brunch");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat((List<?>) response.getBody().get("recipes")).hasSize(2);
        verify(2, postRequestedFor(urlPathEqualTo("/files")).withQueryParam("uploadType", equalTo("multipart")));
        assertThat(count("20270503")).isEqualTo(1);
        assertThat(count("202705")).isEqualTo(1);
        assertThat(ledger()).singleElement().satisfies(e -> assertThat(e).containsEntry("amount", 1L));
    }

    // ---- re-grab rule ---------------------------------------------------------------------------------

    @Test
    void anUnchangedPageIsFreeBeforeThreeMonthsAndChargedAtThreeMonths() throws Exception {
        String url = "https://example.com/cookies";
        at("2027-01-10T10:00:00Z");
        assertThat(save(url).getStatusCode()).isEqualTo(HttpStatus.OK);
        rememberSavedFile(url);

        at("2027-02-10T10:00:00Z");
        WireMock.resetAllRequests();
        ResponseEntity<Map> free = save(url);
        assertThat(free.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(free.getBody()).containsEntry("driveFileId", "file-456");
        verify(0, postRequestedFor(urlPathEqualTo("/files")));
        verify(0, patchRequestedFor(urlPathMatching("/files/.*")));
        assertThat(count("202702")).isZero();
        assertThat(free.getHeaders().getFirst("X-Quota-Remaining")).isEqualTo("2");

        at("2027-04-10T10:00:00Z");
        WireMock.resetAllRequests();
        assertThat(save(url).getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(1, patchRequestedFor(urlPathEqualTo("/files/file-456")).withQueryParam("uploadType", equalTo("media")));
        verify(0, postRequestedFor(urlPathEqualTo("/files")));
        assertThat(count("202704")).isEqualTo(1);
        assertThat(ledger()).extracting(e -> e.get("type")).containsExactlyInAnyOrder("SPEND", "RELEASE", "SPEND");
    }

    @Test
    void aChangedPageCostsOneUnitAndUpdatesTheSameFile() throws Exception {
        String url = "https://example.com/changing";
        at("2027-06-01T10:00:00Z");
        save(url);
        rememberSavedFile(url);

        at("2027-06-02T10:00:00Z");
        geminiReturns(recipeJson("Chocolate Chip Cookies", "Bake for 14 minutes"));
        WireMock.resetAllRequests();
        ResponseEntity<Map> response = save(url);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).containsEntry("driveFileId", "file-456");
        verify(1, patchRequestedFor(urlPathEqualTo("/files/file-456"))
                .withRequestBody(containing("Bake for 14 minutes")));
        verify(0, postRequestedFor(urlPathEqualTo("/files")));
        assertThat(count("20270602")).isEqualTo(1);
        assertThat(count("202706")).isEqualTo(2);
    }

    // ---- JOIN -----------------------------------------------------------------------------------------

    private String openReservation(String url) throws Exception {
        String pageKey = PageKey.forUrl(urlKeyService, url);
        account().collection("recipe_saves").document(pageKey).set(Map.of(
                "funding", "FREE", "state", "RESERVED", "opId", UUID.randomUUID().toString(),
                "authorizedAt", Timestamp.parseTimestamp("2027-07-01T09:59:00Z"),
                "expiresAt", Timestamp.parseTimestamp("2027-07-01T10:14:00Z"),
                "dayWindow", "20270701", "monthWindow", "202707")).get();
        window("20270701").set(Map.of("count", 1L, "userId", userId)).get();
        window("202707").set(Map.of("count", 1L, "userId", userId)).get();
        return pageKey;
    }

    @Test
    void aSaveWhilePageIsReservedWritesNothingAndIs503WhenItStaysOpen() throws Exception {
        String url = "https://example.com/joined";
        at("2027-07-01T10:00:00Z");
        String pageKey = openReservation(url);

        ResponseEntity<Map> response = save(url);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        verify(0, postRequestedFor(urlPathMatching(GEMINI)));
        verify(0, postRequestedFor(urlPathEqualTo("/files")));
        assertThat(count("20270701")).isEqualTo(1);
        assertThat(account().collection("recipe_saves").document(pageKey).get().get().exists()).isTrue();
        assertThat(ledger()).isEmpty();
    }

    @Test
    void aSaveWaitingOnTheHolderStartsOverOnceItSettles() throws Exception {
        String url = "https://example.com/joined-later";
        at("2027-07-01T10:00:00Z");
        String pageKey = openReservation(url);
        // The holder settles only after the waiting request has polled the open reservation once.
        CountDownLatch polled = new CountDownLatch(1);
        doAnswer(inv -> {
            var read = inv.callRealMethod();
            polled.countDown();
            return read;
        }).when(billingStore).findReservation(anyString(), anyString());
        Thread holder = new Thread(() -> {
            try {
                if (polled.await(10, TimeUnit.SECONDS)) {
                    account().collection("recipe_saves").document(pageKey).delete().get();
                }
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        holder.start();

        ResponseEntity<Map> response = save(url);
        holder.join();

        assertThat(polled.getCount()).isZero();
        Mockito.verify(billingStore, Mockito.atLeast(2)).findReservation(userId, pageKey);
        Mockito.verify(billingStore, Mockito.times(2)).reserve(eq(userId), eq(pageKey), any(), anyLong(), anyLong());
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(1, postRequestedFor(urlPathEqualTo("/files")).withQueryParam("uploadType", equalTo("multipart")));
        assertThat(count("20270701")).isEqualTo(2);
        assertThat(ledger()).singleElement().satisfies(e -> assertThat(e).containsEntry("type", "SPEND"));
        assertThat(reservations()).isZero();
    }

    // ---- GET /v1/user/quota ---------------------------------------------------------------------------

    @Test
    void theQuotaEndpointFollowsSavesAndNeverCharges() throws Exception {
        at("2027-08-31T10:00:00Z");
        assertThat(quota()).containsEntry("tier", "FREE")
                .containsEntry("day", Map.of("available", 2, "limit", 2, "resetsAt", "2027-09-01T00:00:00Z"))
                .containsEntry("month", Map.of("available", 10, "limit", 10, "resetsAt", "2027-09-01T00:00:00Z"));
        assertThat((Map<?, ?>) quota().get("balance")).hasSize(2)
                .satisfies(b -> assertThat(b.get("credits")).isEqualTo(0))
                .satisfies(b -> assertThat(b.get("lastPurchasedAt")).isNull());
        assertThat(window("20270831").get().get().exists()).isFalse();
        assertThat(account().get().get().exists()).isFalse();

        account().set(Map.of("availableCredits", 5L,
                "lastPurchasedAt", Timestamp.parseTimestamp("2027-08-20T18:04:00Z"))).get();
        save("https://example.com/quota-a");
        save("https://example.com/quota-b");
        save("https://example.com/quota-c");

        Map<String, Object> after = quota();
        assertThat((Map<?, ?>) after.get("day")).satisfies(d -> assertThat(d.get("available")).isEqualTo(0));
        assertThat((Map<?, ?>) after.get("month")).satisfies(m -> assertThat(m.get("available")).isEqualTo(8));
        assertThat(after).containsEntry("balance",
                Map.of("credits", 4, "lastPurchasedAt", "2027-08-20T18:04:00Z"));
        assertThat(quota()).isEqualTo(after);

        at("2027-09-01T00:00:00Z");
        assertThat(quota()).containsEntry("day",
                Map.of("available", 2, "limit", 2, "resetsAt", "2027-09-02T00:00:00Z"));
    }

    @Test
    void theQuotaEndpointShowsNoWindowsForAnUnlimitedTier() throws Exception {
        at("2027-08-31T10:00:00Z");
        firestore.collection("users").document(userId).update("tier", "PRO").get();

        assertThat(quota()).containsKeys("day", "month").containsEntry("tier", "PRO")
                .satisfies(q -> assertThat(q.get("day")).isNull())
                .satisfies(q -> assertThat(q.get("month")).isNull());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> quota() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth("test-firebase-token");
        ResponseEntity<Map> response = restTemplate.exchange("http://localhost:" + port + "/v1/user/quota",
                org.springframework.http.HttpMethod.GET, new HttpEntity<>(headers), Map.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(response.getHeaders().containsHeader("X-Quota-Outcome")).isFalse();
        return response.getBody();
    }

    // ---- buying credits with the fake provider ---------------------------------------------------------

    @Test
    void aListedUserBuysCreditsAndSavesWithThem() throws Exception {
        signIn(BUYER);
        at("2027-10-05T10:00:00Z");
        save("https://example.com/buy-a");
        save("https://example.com/buy-b");
        assertDenied(save("https://example.com/buy-c"), "2027-10-06T00:00:00Z");
        assertThat(credits("GET", "/packs", null).getBody())
                .isEqualTo(Map.of("packs", List.of(Map.of("id", "credits_5", "credits", 5))));

        // Declined first: nothing is added, and the read shows the same state
        Map<String, Object> declined = start();
        assertThat(confirm(declined, "decline")).containsEntry("status", "DECLINED");
        assertThat(credits("GET", "/purchases/" + declined.get("id"), null).getBody())
                .containsEntry("status", "DECLINED").containsEntry("paidAt", null);
        Map<String, Object> canceled = start();
        assertThat(confirm(canceled, "cancel")).containsEntry("status", "CANCELED");
        assertThat(balance()).isNull();

        Map<String, Object> purchase = start();
        assertThat(purchase).containsOnlyKeys("id", "status", "packId", "credits", "provider", "checkoutUrl",
                        "createdAt", "paidAt")
                .containsEntry("status", "PENDING").containsEntry("packId", "credits_5").containsEntry("credits", 5)
                .containsEntry("provider", "fake").containsEntry("checkoutUrl", null).containsEntry("paidAt", null);
        assertThat(confirm(purchase, null)).containsEntry("status", "PENDING");
        Map<String, Object> paid = confirm(purchase, "pay");
        assertThat(paid).containsEntry("status", "PAID");
        assertThat(paid.get("paidAt")).isNotNull();
        assertThat(confirm(purchase, "pay")).isEqualTo(paid);
        assertThat(confirm(purchase, "cancel")).isEqualTo(paid);
        assertThat(balance()).isEqualTo(5);

        ResponseEntity<Map> saved = save("https://example.com/buy-c");
        assertCharged(saved, "ALLOWED_CREDIT", "0");
        assertThat((Map<?, ?>) quota().get("balance")).satisfies(b -> assertThat(b.get("credits")).isEqualTo(4))
                .satisfies(b -> assertThat(b.get("lastPurchasedAt")).isEqualTo(paid.get("paidAt")));

        assertRefused(credits("POST", "/purchases", Map.of("packId", "credits_500")), 400, "INVALID_PURCHASE");
        assertThat(credits("POST", "/purchases", Map.of()).getStatusCode().value()).isEqualTo(400);
        assertRefused(credits("POST", "/purchases/" + start().get("id") + "/confirm", Map.of("proof", "free")),
                400, "INVALID_PURCHASE");
        assertRefused(credits("GET", "/purchases/" + UUID.randomUUID(), null), 404, "PURCHASE_NOT_FOUND");
        assertRefused(credits("GET", "/purchases/not-an-id", null), 404, "PURCHASE_NOT_FOUND");
    }

    @Test
    void anyoneElseCannotBuyOrTouchAnotherUsersPurchase() throws Exception {
        String stranger = userId;
        signIn(BUYER);
        Map<String, Object> theirs = start();
        signIn(stranger);

        assertThat(credits("GET", "/packs", null).getBody()).isEqualTo(Map.of("packs", List.of()));
        assertRefused(credits("POST", "/purchases", Map.of("packId", "credits_5")), 403, "PURCHASES_NOT_AVAILABLE");
        assertRefused(credits("GET", "/purchases/" + theirs.get("id"), null), 404, "PURCHASE_NOT_FOUND");
        assertRefused(credits("POST", "/purchases/" + theirs.get("id") + "/confirm", Map.of("proof", "pay")),
                404, "PURCHASE_NOT_FOUND");
        assertThat(account().get().get().exists()).isFalse();
        assertThat(account().collection("purchases").get().get().isEmpty()).isTrue();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> start() {
        ResponseEntity<Map> response = credits("POST", "/purchases", Map.of("packId", "credits_5"));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return response.getBody();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> confirm(Map<String, Object> purchase, String proof) {
        ResponseEntity<Map> response = credits("POST", "/purchases/" + purchase.get("id") + "/confirm",
                proof == null ? Map.of() : Map.of("proof", proof));
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    private ResponseEntity<Map> credits(String method, String path, Object body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth("test-firebase-token");
        return restTemplate.exchange("http://localhost:" + port + "/v1/credits" + path,
                org.springframework.http.HttpMethod.valueOf(method), new HttpEntity<>(body, headers), Map.class);
    }

    private static void assertRefused(ResponseEntity<Map> response, int status, String error) {
        assertThat(response.getStatusCode().value()).isEqualTo(status);
        assertThat(response.getBody()).containsEntry("error", error);
    }

    // ---- helpers --------------------------------------------------------------------------------------

    private static void at(String instant) {
        CLOCK.set(Instant.parse(instant));
    }

    private ResponseEntity<Map> save(String url) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth("test-firebase-token");
        headers.set("Content-Type", "application/json");
        return restTemplate.postForEntity("http://localhost:" + port + "/v1/recipes?compression=none",
                new HttpEntity<>(new Request("<html><body><h1>Cookies</h1></body></html>", "Cookies", url), headers),
                Map.class);
    }

    private static void assertCharged(ResponseEntity<Map> response, String outcome, String remaining) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getFirst("X-Quota-Outcome")).isEqualTo(outcome);
        assertThat(response.getHeaders().getFirst("X-Quota-Remaining")).isEqualTo(remaining);
    }

    private static void assertDenied(ResponseEntity<Map> response, String resetsAt) {
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(response.getHeaders().getFirst("Retry-After")).isNotNull();
        assertThat(response.getBody())
                .containsOnlyKeys("error", "remainingQuota", "remainingCredits", "resetsAt")
                .containsEntry("error", "QUOTA_EXCEEDED")
                .containsEntry("remainingQuota", 0)
                .containsEntry("resetsAt", resetsAt);
    }

    /**
     * Makes Drive return the file written by the last save as the page's tagged file, modified at the
     * test clock's current time (when that save ran).
     */
    private void rememberSavedFile(String url) {
        List<LoggedRequest> uploads = findAll(postRequestedFor(urlPathEqualTo("/files"))
                .withQueryParam("uploadType", equalTo("multipart")));
        String body = uploads.get(uploads.size() - 1).getBodyAsString();
        int start = body.indexOf(YAML_PART) + YAML_PART.length();
        String yaml = body.substring(start, body.indexOf("\r\n--", start));
        String pageKey = PageKey.forUrl(urlKeyService, url);
        stubFor(get(urlPathEqualTo("/files"))
                .withQueryParam("q", containing("appProperties has"))
                .atPriority(1)
                .willReturn(okJson("""
                        {"files":[{"id":"file-456","name":"chocolate-chip-cookies.yaml","modifiedTime":"%s",
                          "appProperties":{"sarPageKey":"%s","sarOutput":"1"}}]}""".formatted(CLOCK.instant(), pageKey))));
        stubFor(get(urlPathEqualTo("/files/file-456"))
                .withQueryParam("alt", equalTo("media"))
                .willReturn(aResponse().withStatus(200).withBody(yaml)));
    }

    private void driveStubs() {
        stubFor(get(urlPathEqualTo("/files"))
                .withQueryParam("q", containing("in parents"))
                .willReturn(okJson("{\"files\": []}")));
        stubFor(post(urlPathEqualTo("/files"))
                .willReturn(okJson("{\"id\": \"file-456\", \"name\": \"chocolate-chip-cookies.yaml\"}")));
        stubFor(patch(urlPathMatching("/files/.*"))
                .willReturn(okJson("{\"id\": \"file-456\"}")));
    }

    private static String recipeJson(String title, String step) {
        return """
                {\\"is_recipe\\": true, \\"schema_version\\": \\"1.0.0\\", \\"recipe_version\\": \\"1.0.0\\", \
                \\"metadata\\": {\\"title\\": \\"%s\\", \\"source\\": \\"https://example.com/recipe\\", \
                \\"servings\\": 24}, \\"description\\": \\"Classic\\", \
                \\"ingredients\\": [{\\"item\\": \\"Flour\\", \\"amount\\": \\"2\\", \\"unit\\": \\"cups\\"}], \
                \\"instructions\\": [{\\"step\\": 1, \\"description\\": \\"%s\\"}]}""".formatted(title, step);
    }

    private static void geminiReturns(String recipes) {
        stubFor(post(urlPathMatching(GEMINI)).willReturn(aResponse()
                .withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("""
                        {"candidates": [{"content": {"parts": [{"text": "{\\"is_recipe\\": true, \
                        \\"recipe_confidence\\": 0.95, \\"recipes\\": [%s]}"}]}}]}""".formatted(recipes))));
    }

    private DocumentReference account() {
        return firestore.collection("billing_accounts").document(userId);
    }

    private DocumentReference window(String key) {
        return firestore.collection("quota_windows").document(userId + "::RECIPE_EXTRACTION::" + key);
    }

    private Long count(String key) throws Exception {
        Long count = window(key).get().get().getLong("count");
        return count == null ? 0L : count;
    }

    private Long balance() throws Exception {
        return account().get().get().getLong("availableCredits");
    }

    private List<Map<String, Object>> ledger() throws Exception {
        return account().collection("ledger").get().get().getDocuments().stream().map(d -> d.getData()).toList();
    }

    private int reservations() throws Exception {
        return account().collection("recipe_saves").get().get().size();
    }

    /** A clock the test sets; it then ticks in real time, so waits with a deadline still end. */
    static final class MutableClock extends Clock {
        private volatile Instant base = Instant.parse("2027-01-01T00:00:00Z");
        private volatile long setAtNanos = System.nanoTime();

        void set(Instant instant) {
            base = instant;
            setAtNanos = System.nanoTime();
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return base.plusNanos(System.nanoTime() - setAtNanos);
        }
    }

    @TestConfiguration
    static class TestBeans {
        @Bean
        @Primary
        public Clock testClock() {
            return CLOCK;
        }

        @Bean
        @Primary
        public Firestore firestore() {
            return FirestoreEmulator.client(FIRESTORE_PROJECT);
        }

        @Bean
        @Primary
        public FirebaseAuth firebaseAuth() throws Exception {
            FirebaseAuth auth = Mockito.mock(FirebaseAuth.class);
            FirebaseToken token = Mockito.mock(FirebaseToken.class);
            Mockito.when(token.getUid()).thenAnswer(inv -> currentUser);
            Mockito.when(token.getEmail()).thenReturn("billing@example.com");
            Mockito.when(token.isEmailVerified()).thenReturn(true);
            Mockito.when(auth.verifyIdToken(Mockito.anyString())).thenReturn(token);
            return auth;
        }

        @Bean
        @Primary
        public TokenEncryptionService tokenEncryptionService() throws Exception {
            TokenEncryptionService service = Mockito.mock(TokenEncryptionService.class);
            Mockito.when(service.encrypt(Mockito.anyString())).thenAnswer(inv -> "encrypted-" + inv.getArgument(0));
            Mockito.when(service.decrypt(Mockito.anyString())).thenAnswer(inv -> {
                String encrypted = inv.getArgument(0);
                return encrypted.startsWith("encrypted-") ? encrypted.substring(10) : encrypted;
            });
            return service;
        }
    }
}
