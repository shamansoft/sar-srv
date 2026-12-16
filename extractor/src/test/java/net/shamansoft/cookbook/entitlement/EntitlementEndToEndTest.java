package net.shamansoft.cookbook.entitlement;

import com.google.api.core.ApiFutures;
import net.shamansoft.cookbook.config.TestFirebaseConfig;
import net.shamansoft.cookbook.dto.RecipeResponse;
import net.shamansoft.cookbook.dto.StorageInfo;
import net.shamansoft.cookbook.dto.StorageType;
import net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Authorization;
import net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Disposition;
import net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.EntryType;
import net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Funding;
import net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Reservation;
import net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.Settlement;
import net.shamansoft.cookbook.entitlement.FirestoreRecipeSaveBilling.State;
import net.shamansoft.cookbook.html.HtmlCleaner;
import net.shamansoft.cookbook.html.HtmlExtractor;
import net.shamansoft.cookbook.html.HtmlFetcher;
import net.shamansoft.cookbook.service.Compressor;
import net.shamansoft.cookbook.service.DriveService;
import net.shamansoft.cookbook.service.RecipeStoreService;
import net.shamansoft.cookbook.service.RecipeValidationService;
import net.shamansoft.cookbook.service.StorageService;
import net.shamansoft.cookbook.service.TokenService;
import net.shamansoft.cookbook.service.Transformer;
import net.shamansoft.cookbook.service.UserProfileService;
import net.shamansoft.recipe.model.Ingredient;
import net.shamansoft.recipe.model.Instruction;
import net.shamansoft.recipe.model.Recipe;
import net.shamansoft.recipe.model.RecipeMetadata;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * End-to-end check, in a real Spring Boot context, that the recipe-creation POSTs are billed per page by
 * {@link PageSaveBilling} through the real RecipeService, response advice and exception handler. Only the
 * Firestore reservation store and the external services are mocked.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "entitlement.timeouts.join-wait-ms=30", "entitlement.timeouts.join-poll-ms=10"})
@AutoConfigureTestRestTemplate
@Import(TestFirebaseConfig.class)
class EntitlementEndToEndTest {

    private static final String RECIPE_PATH = "/v1/recipes";
    private static final Instant RESET = Instant.parse("2026-03-20T00:00:00Z");
    private static final UUID OP = UUID.randomUUID();

    @Autowired
    private TestRestTemplate restTemplate;

    @MockitoBean
    private FirestoreRecipeSaveBilling store;
    @MockitoBean
    private EntitlementService entitlementService;
    @MockitoBean
    private HtmlExtractor htmlExtractor;
    @MockitoBean
    private HtmlCleaner htmlCleaner;
    @MockitoBean
    private Transformer transformer;
    @MockitoBean
    private DriveService driveService;
    @MockitoBean
    private TokenService tokenService;
    @MockitoBean
    private RecipeStoreService recipeStoreService;
    @MockitoBean
    private UserProfileService userProfileService;
    @MockitoBean
    private StorageService storageService;
    @MockitoBean
    private Compressor compressor;
    @MockitoBean
    private HtmlFetcher htmlFetcher;
    @MockitoBean
    private RecipeValidationService recipeValidationService;

    @BeforeEach
    void setUp() throws Exception {
        when(entitlementService.resolveTier(anyString(), any())).thenReturn(UserTier.FREE);
        when(storageService.getStorageInfo(anyString())).thenReturn(StorageInfo.builder()
                .type(StorageType.GOOGLE_DRIVE).connected(true).accessToken("token")
                .connectedAt(Instant.now()).folderId("folder").build());
        when(recipeStoreService.findCachedRecipes(anyString())).thenReturn(Optional.empty());
        when(htmlExtractor.extractHtml(anyString(), any())).thenReturn("<html/>");
        when(transformer.transform(anyString(), anyString())).thenReturn(Transformer.Response.recipe(recipe()));
        when(recipeValidationService.toYaml(any(Recipe.class))).thenReturn("yaml");
        when(driveService.generateFileName(anyString())).thenReturn("pie.yaml");
        when(driveService.uploadRecipeYaml(any(), any(), any(), any(), any()))
                .thenReturn(new DriveService.UploadResult("file-1", "https://drive/file-1"));
        when(store.settle(anyString(), anyString(), any(), any()))
                .thenReturn(ApiFutures.immediateFuture(new Settlement(EntryType.SPEND, Funding.FREE, 1)));
    }

    private static Recipe recipe() {
        return new Recipe(true, "1.0.0", "1.0.0",
                new RecipeMetadata("Pie", "http://example.com", null, "en", null, null, null, 4,
                        null, null, null, null, null),
                null, List.of(new Ingredient("flour", "1", "cup", null, false, null, "main")), null,
                List.of(new Instruction(1, "Bake", null, null, null)), null, null, null);
    }

    private void reserveReturns(Disposition disposition, Funding funding, RecipeSaveQuota quota) {
        Reservation reservation = disposition == Disposition.DENIED ? null
                : new Reservation(funding, State.RESERVED, OP, Instant.EPOCH, Instant.EPOCH);
        when(store.reserve(anyString(), anyString(), any(), anyLong(), anyLong()))
                .thenReturn(ApiFutures.immediateFuture(new Authorization(disposition, reservation, RESET, quota)));
    }

    private ResponseEntity<Map> post() {
        return post("http://example.com");
    }

    private ResponseEntity<Map> post(String url) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth("test-firebase-token");
        return restTemplate.postForEntity(RECIPE_PATH + "?compression=none", new HttpEntity<>(
                Map.of("url", url, "title", "Test", "html", "<html/>"), headers), Map.class);
    }

    @Test
    void deniedPageReturnsTheQuotaExceededResponse() throws Exception {
        reserveReturns(Disposition.DENIED, null, new RecipeSaveQuota(2, 2, 10, 2, 0));

        ResponseEntity<Map> response = post();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(response.getHeaders().getFirst("Retry-After")).isNotNull();
        assertThat(response.getHeaders().getFirst("X-Quota-Outcome")).isNull();
        assertThat(response.getBody()).containsOnlyKeys("error", "remainingQuota", "remainingCredits", "resetsAt")
                .containsEntry("error", "QUOTA_EXCEEDED")
                .containsEntry("remainingQuota", 0)
                .containsEntry("resetsAt", RESET.toString());
        verify(transformer, never()).transform(anyString(), anyString());
    }

    @Test
    void chargedSaveReturnsQuotaHeadersAndSpends() {
        reserveReturns(Disposition.ACQUIRED, Funding.FREE, new RecipeSaveQuota(2, 1, 10, 1, 0));

        ResponseEntity<Map> response = post();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getFirst("X-Quota-Outcome")).isEqualTo("ALLOWED_FREE_QUOTA");
        assertThat(response.getHeaders().getFirst("X-Quota-Remaining")).isEqualTo("1");
        assertThat(response.getHeaders().getFirst("X-Quota-Resets-At")).isEqualTo(RESET.toString());
        verify(store).reserve(anyString(), anyString(), eq(UserTier.FREE), eq(2L), eq(10L));
        verify(store).settle(anyString(), anyString(), eq(OP), eq(EntryType.SPEND));
    }

    @Test
    void purchasedCreditSaveReportsTheBalance() {
        reserveReturns(Disposition.ACQUIRED, Funding.PURCHASED, new RecipeSaveQuota(2, 2, 10, 2, 4));

        ResponseEntity<Map> response = post();

        assertThat(response.getHeaders().getFirst("X-Quota-Outcome")).isEqualTo("ALLOWED_CREDIT");
        assertThat(response.getHeaders().getFirst("X-Credits-Remaining")).isEqualTo("4");
    }

    @Test
    void billingOutageReturns503WithoutSaving() {
        when(store.reserve(anyString(), anyString(), any(), anyLong(), anyLong()))
                .thenReturn(ApiFutures.immediateFailedFuture(new IllegalStateException("UNAVAILABLE")));

        ResponseEntity<Map> response = post();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody()).containsEntry("error", "Service Unavailable");
        verify(transformer, never()).transform(anyString(), anyString());
        verify(driveService, never()).uploadRecipeYaml(any(), any(), any(), any(), any());
    }

    @Test
    void aSaveWaitingOnAnotherSaveOfThePageWritesNothingAndReturns503() {
        reserveReturns(Disposition.JOIN, Funding.FREE, new RecipeSaveQuota(2, 1, 10, 1, 0));
        when(store.findReservation(anyString(), anyString())).thenReturn(ApiFutures.immediateFuture(Optional.of(
                new Reservation(Funding.FREE, State.RESERVED, OP, Instant.EPOCH, Instant.parse("2100-01-01T00:00:00Z")))));

        ResponseEntity<Map> response = post();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        verify(transformer, never()).transform(anyString(), anyString());
        verify(driveService, never()).uploadRecipeYaml(any(), any(), any(), any(), any());
        verify(store, never()).settle(any(), any(), any(), any());
    }

    @Test
    void notARecipeReleasesTheReservation() {
        reserveReturns(Disposition.ACQUIRED, Funding.FREE, new RecipeSaveQuota(2, 2, 10, 2, 0));
        when(transformer.transform(anyString(), anyString())).thenReturn(Transformer.Response.notRecipe());

        ResponseEntity<Map> response = post();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(store).settle(anyString(), anyString(), eq(OP), eq(EntryType.RELEASE));
        assertThat(response.getHeaders().getFirst("X-Quota-Remaining")).isEqualTo("1");
    }

    @Test
    void paidTierSavesEvenWhenBillingIsDown() {
        when(entitlementService.resolveTier(anyString(), any())).thenReturn(UserTier.PRO);
        when(store.reserve(anyString(), anyString(), any(), anyLong(), anyLong()))
                .thenReturn(ApiFutures.immediateFailedFuture(new IllegalStateException("UNAVAILABLE")));

        ResponseEntity<Map> response = post();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getHeaders().getFirst("X-Quota-Outcome")).isEqualTo("ALLOWED_PAID");
        verify(store, never()).reserve(any(), any(), any(), anyLong(), anyLong());
        verify(store, never()).settle(any(), any(), any(), any());
        verify(driveService).uploadRecipeYaml(any(), any(), any(), any(), any());
    }

    /**
     * Before page billing, an unparsable URL failed in ContentHashService with a RuntimeException and the
     * generic handler answered 500 (after the aspect had already charged quota). It still answers 500,
     * now before any billing call.
     */
    @Test
    void aMalformedUrlKeepsItsPreviousStatusAndIsNotBilled() {
        ResponseEntity<Map> response = post("http://bad host/recipe");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(response.getBody()).containsEntry("error", "Internal Server Error");
        verify(store, never()).reserve(any(), any(), any(), anyLong(), anyLong());
        verify(transformer, never()).transform(anyString(), anyString());
    }
}
