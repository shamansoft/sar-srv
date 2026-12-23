package net.shamansoft.cookbook.service;

import net.shamansoft.cookbook.exception.InvalidUrlException;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.ParameterizedTest;
import net.shamansoft.cookbook.dto.StorageInfo;
import net.shamansoft.cookbook.dto.StorageType;
import net.shamansoft.cookbook.entitlement.EntitlementException;
import net.shamansoft.cookbook.entitlement.EntitlementOutcome;
import net.shamansoft.cookbook.entitlement.EntitlementResult;
import net.shamansoft.cookbook.entitlement.PageSaveBilling;
import net.shamansoft.cookbook.exception.DatabaseUnavailableException;
import net.shamansoft.cookbook.exception.StorageNotConnectedException;
import net.shamansoft.cookbook.html.HtmlExtractor;
import net.shamansoft.cookbook.service.gemini.GeminiRestTransformer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** How RecipeService drives page billing around extraction. */
class RecipeServiceBillingTest {
    private static final String USER = "user-1";
    private static final String URL = "https://example.com/pie";

    private final StorageService storageService = mock(StorageService.class);
    private final StorageProviderResolver resolver = mock(StorageProviderResolver.class);
    private final RecipeStoreService store = mock(RecipeStoreService.class);
    private final HtmlExtractor htmlExtractor = mock(HtmlExtractor.class);
    private final Transformer transformer = mock(Transformer.class);
    private final GeminiRestTransformer gemini = mock(GeminiRestTransformer.class);
    private final PageSaveBilling billing = mock(PageSaveBilling.class);
    private final PageSaveBilling.PageSave save = mock(PageSaveBilling.PageSave.class);
    private final UrlKeyService urls = new UrlKeyService();
    private RecipeService service;

    @BeforeEach
    void setUp() {
        when(storageService.getStorageInfo(USER)).thenReturn(StorageInfo.builder().type(StorageType.GOOGLE_DRIVE)
                .connected(true).accessToken("t").connectedAt(Instant.now()).folderId("folder").build());
        when(resolver.resolve(any())).thenReturn(mock(StorageProvider.class));
        when(store.findCachedRecipes(anyString())).thenReturn(Optional.empty());
        when(billing.begin(anyString(), anyString())).thenReturn(save);
        service = new RecipeService(urls, resolver, storageService, store, new RecipeParser(), new RecipeMapper(),
                htmlExtractor, mock(Compressor.class), transformer, gemini,
                new RecipePostProcessor("1.0.0", Clock.systemUTC(), new RecipeAdjustmentService()),
                mock(PageFingerprintService.class), Clock.systemUTC(), billing,
                new RecipePageSaver(new RecipeParser(), new RecipeValidationService(), urls, Clock.systemUTC()));
    }

    @Test
    void chargesTheNormalizedUrlPageBeforeExtracting() throws IOException {
        when(htmlExtractor.extractHtml(any(), any())).thenReturn("<html/>");
        when(transformer.transform(anyString(), anyString())).thenReturn(Transformer.Response.notRecipe());

        service.createRecipe(USER, URL + "?utm_source=x", "<html/>", null, "Pie");

        verify(billing).begin(USER, PageKey.forUrl(urls, URL));
        verify(save).release();
    }

    @Test
    void aDeniedPageIsNeverExtracted() {
        when(billing.begin(anyString(), anyString())).thenThrow(new EntitlementException(
                new EntitlementResult(false, EntitlementOutcome.DENIED_QUOTA, 0, null, Instant.EPOCH)));

        assertThatThrownBy(() -> service.createRecipeFromUrl(USER, URL, "Pie"))
                .isInstanceOf(EntitlementException.class);
        verifyNoInteractions(htmlExtractor, transformer);
    }

    @Test
    void aBillingOutageIsNeverExtracted() {
        when(billing.begin(anyString(), anyString())).thenThrow(new DatabaseUnavailableException("down"));

        assertThatThrownBy(() -> service.createRecipe(USER, URL, null, null, "Pie"))
                .isInstanceOf(DatabaseUnavailableException.class);
        verifyNoInteractions(htmlExtractor, transformer);
    }

    @Test
    void anExtractionFailureReleases() throws IOException {
        when(htmlExtractor.fetchWithFallback(URL)).thenThrow(new IllegalStateException("blocked"));

        assertThatThrownBy(() -> service.createRecipeFromUrl(USER, URL, "Pie")).hasMessage("blocked");
        verify(save).release();
        verify(save, never()).spend();
    }

    @Test
    void noStorageMeansNoReservation() {
        when(storageService.getStorageInfo(USER)).thenReturn(StorageInfo.builder().type(StorageType.GOOGLE_DRIVE)
                .connected(true).accessToken("t").connectedAt(Instant.now()).build());

        assertThatThrownBy(() -> service.createRecipe(USER, URL, null, null, "Pie"))
                .isInstanceOf(StorageNotConnectedException.class);
        verifyNoInteractions(billing);
    }

    @Test
    void aCustomRecipeIsKeyedByItsTextAndReleasesWhenStructuringFails() {
        when(gemini.transformDescription("2 eggs")).thenThrow(new IllegalStateException("model down"));

        assertThatThrownBy(() -> service.createRecipeFromDescription(USER, "2 eggs", "Eggs", URL, null))
                .hasMessage("model down");
        verify(billing).begin(USER, PageKey.forContent("2 eggs"));
        verify(save).release();
    }

    @ParameterizedTest
    @ValueSource(strings = {"not a url", "foo", "example.com/pie", "https://", "https:///pie", "http://bad host/",
            "mailto:a@b.c", "about:blank", "localhost:8080/pie"})
    void aStringThatIsNoUrlIsRejectedBeforeBilling(String url) {
        assertThatThrownBy(() -> service.createRecipe(USER, url, "<html/>", null, "Pie"))
                .isInstanceOf(InvalidUrlException.class);

        verifyNoInteractions(billing, transformer);
    }
}
