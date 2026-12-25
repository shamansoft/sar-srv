package net.shamansoft.cookbook.usage;

import net.shamansoft.cookbook.client.ClientException;
import net.shamansoft.cookbook.exception.SaveInProgressException;
import net.shamansoft.cookbook.exception.StorageNotConnectedException;
import net.shamansoft.cookbook.exception.UrlFetchException;
import net.shamansoft.cookbook.html.strategy.Strategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.context.request.RequestContextHolder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(OutputCaptureExtension.class)
class SaveEventTest {

    private static final String TRACE = "0123456789abcdef0123456789abcdef";

    @AfterEach
    void tearDown() {
        RequestContextHolder.resetRequestAttributes();
    }

    static List<JsonNode> events(CapturedOutput output, String name) {
        ObjectMapper mapper = new ObjectMapper();
        return output.getOut().lines().filter(line -> line.startsWith("{\"event\":\"" + name + "\""))
                .map(mapper::readTree).toList();
    }

    @Test
    void printsOneEventWithWhatTheSaveRecorded(CapturedOutput output) {
        String result = SaveEvent.record("url", () -> {
            SaveEvent.current().cacheMiss();
            SaveEvent.current().cleaned(Strategy.STRUCTURED_DATA, "jev");
            SaveEvent.current().adaptiveRetry(Strategy.CONTENT_FILTER);
            ModelCall call = ModelCall.start("gemini", "flash", "extract");
            call.tokens(100, 40, 20, 5);
            call.finish("SUCCESS", true);
            SaveEvent.current().outcome("saved", 2);
            return "done";
        });

        assertThat(result).isEqualTo("done");
        assertThat(events(output, "save")).singleElement().satisfies(e -> {
            assertThat(e.path("severity").asString()).isEqualTo("INFO");
            assertThat(e.path("endpoint").asString()).isEqualTo("url");
            assertThat(e.path("outcome").asString()).isEqualTo("saved");
            assertThat(e.path("cache").asString()).isEqualTo("miss");
            assertThat(e.path("strategy_first").asString()).isEqualTo("STRUCTURED_DATA");
            assertThat(e.path("strategy_final").asString()).isEqualTo("CONTENT_FILTER");
            assertThat(e.path("adaptive_retries").asInt()).isEqualTo(1);
            assertThat(e.path("model_calls").asInt()).isEqualTo(1);
            assertThat(e.path("tokens_in").asInt()).isEqualTo(100);
            assertThat(e.path("tokens_out").asInt()).isEqualTo(25);
        });
        assertThat(events(output, "model_call")).singleElement()
                .satisfies(e -> assertThat(e.path("cached_tokens").asInt()).isEqualTo(40));
    }

    @Test
    void printsTheTimeOfEachStep(CapturedOutput output) {
        assertThatThrownBy(() -> SaveEvent.record("url", () -> {
            SaveEvent.current().time(SaveEvent.Step.STORAGE_FIND, () -> pause(20));
            SaveEvent.current().time(SaveEvent.Step.STORAGE_FIND, () -> pause(20));
            ModelCall call = ModelCall.start("gemini", "flash", "extract");
            pause(20);
            call.finish("SUCCESS", true);
            return SaveEvent.current().time(SaveEvent.Step.STORAGE_WRITE, () -> {
                pause(20);
                throw new java.io.IOException("x");
            });
        })).isInstanceOf(java.io.IOException.class);

        JsonNode event = events(output, "save").getFirst();
        assertThat(event.path("storage_find_ms").asInt()).isGreaterThanOrEqualTo(40);
        assertThat(event.path("model_ms").asInt()).isGreaterThanOrEqualTo(20);
        assertThat(event.path("storage_write_ms").asInt()).isGreaterThanOrEqualTo(20);
        for (String step : List.of("connect_ms", "reserve_ms", "cache_ms", "page_ms", "settle_ms")) {
            assertThat(event.path(step).isNumber()).as(step).isTrue();
            assertThat(event.path(step).asInt()).as(step).isZero();
        }
    }

    private static Void pause(long millis) throws InterruptedException {
        Thread.sleep(millis);
        return null;
    }

    @Test
    void failedLookupIsNotCountedAsAMiss(CapturedOutput output) {
        SaveEvent.record("page", () -> {
            SaveEvent.current().cache("lookup_failed");
            SaveEvent.current().cacheMiss();
            return null;
        });

        assertThat(events(output, "save").getFirst().path("cache").asString()).isEqualTo("lookup_failed");
    }

    @Test
    void failedSaveIsPrintedWithoutTheExceptionMessage(CapturedOutput output) {
        assertThatThrownBy(() -> SaveEvent.record("page", () -> {
            SaveEvent.current().phase(SaveEvent.Phase.STORE);
            throw new ClientException("secret file name");
        })).isInstanceOf(ClientException.class);

        JsonNode event = events(output, "save").getFirst();
        assertThat(event.path("outcome").asString()).isEqualTo("storage_error");
        assertThat(event.path("severity").asString()).isEqualTo("ERROR");
        assertThat(event.path("error_class").asString()).isEqualTo("ClientException");
        assertThat(event.toString()).doesNotContain("secret");
    }

    @Test
    void sameExceptionMeansTheModelFailedDuringExtraction(CapturedOutput output) {
        assertThat(outcomeOf(output, SaveEvent.Phase.EXTRACT, new ClientException("x"))).isEqualTo("model_error");
    }

    @Test
    void pageAndUserProblemsDoNotAlert(CapturedOutput output) {
        outcomeOf(output, SaveEvent.Phase.EXTRACT, new UrlFetchException("https://a.example", 403));
        outcomeOf(output, SaveEvent.Phase.CONNECT, new StorageNotConnectedException("x"));

        assertThat(events(output, "save")).extracting(e -> e.path("outcome").asString())
                .containsExactly("fetch_failed", "storage_not_connected");
        assertThat(events(output, "save")).allMatch(e -> e.path("severity").asString().equals("WARNING"));
    }

    @Test
    void storageErrorsTheUserMustFixDoNotAlert(CapturedOutput output) {
        assertThat(outcomeOf(output, SaveEvent.Phase.STORE, storageFailure(401))).isEqualTo("storage_not_connected");
        assertThat(outcomeOf(output, SaveEvent.Phase.STORE, storageFailure(409))).isEqualTo("storage_rejected");
        assertThat(outcomeOf(output, SaveEvent.Phase.INPUT, new IllegalArgumentException())).isEqualTo("invalid_request");
        assertThat(outcomeOf(output, SaveEvent.Phase.BILLING, new SaveInProgressException("x"))).isEqualTo("save_in_progress");
        assertThat(events(output, "save")).allMatch(e -> e.path("severity").asString().equals("WARNING"));

        assertThat(outcomeOf(output, SaveEvent.Phase.STORE, storageFailure(503))).isEqualTo("storage_error");
    }

    private static ClientException storageFailure(int status) {
        return new ClientException("x", HttpClientErrorException.create(
                HttpStatusCode.valueOf(status), "", HttpHeaders.EMPTY, new byte[0], null));
    }

    @Test
    void recipesLostToValidationAreNotANonRecipePage(CapturedOutput output) {
        SaveEvent.record("page", () -> {
            SaveEvent.current().validation("failed", 1);
            SaveEvent.current().outcome("not_recipe", 0);
            return null;
        });
        SaveEvent.record("page", () -> {
            SaveEvent.current().validation("failed", 1);
            SaveEvent.current().adaptiveRetry(Strategy.FALLBACK);
            SaveEvent.current().outcome("not_recipe", 0);
            return null;
        });

        assertThat(events(output, "save")).extracting(e -> e.path("outcome").asString())
                .containsExactly("empty_result", "not_recipe");
    }

    @Test
    void recipePageWithoutARecipeAlerts(CapturedOutput output) {
        SaveEvent.record("page", () -> {
            SaveEvent.current().outcome("empty_result", 0);
            return null;
        });

        assertThat(events(output, "save").getFirst().path("severity").asString()).isEqualTo("ERROR");
    }

    @Test
    void outsideASaveNothingIsRecordedOrPrinted(CapturedOutput output) {
        SaveEvent.current().cache("hit_fresh");

        assertThat(output.getOut()).doesNotContain("hit_fresh");
    }

    @Test
    void spentQuotaAlertsAndAPassingServerErrorDoesNot(CapturedOutput output) {
        for (int status : new int[]{429, 503}) {
            ModelCall call = ModelCall.start("gemini", "flash", "extract");
            call.httpStatus(status);
            call.finish("OTHER", false);
        }

        assertThat(events(output, "model_call")).extracting(e -> e.path("severity").asString())
                .containsExactly("ERROR", "WARNING");
    }

    @Test
    void traceNameComesFromTheCloudTraceHeader() {
        assertThat(UsageLog.trace("proj", TRACE + "/123;o=1")).isEqualTo("projects/proj/traces/" + TRACE);
        assertThat(UsageLog.trace("proj", "not a trace")).isNull();
        assertThat(UsageLog.trace("proj", null)).isNull();
        assertThat(UsageLog.trace(null, TRACE)).isNull();
    }

    private static String outcomeOf(CapturedOutput output, SaveEvent.Phase phase, RuntimeException failure) {
        assertThatThrownBy(() -> SaveEvent.record("page", () -> {
            SaveEvent.current().phase(phase);
            throw failure;
        })).isSameAs(failure);
        return events(output, "save").getLast().path("outcome").asString();
    }
}
