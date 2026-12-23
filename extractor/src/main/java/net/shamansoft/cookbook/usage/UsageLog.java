package net.shamansoft.cookbook.usage;

import lombok.extern.slf4j.Slf4j;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * Prints usage events, one JSON object per line, to stdout. Cloud Run parses such a line into {@code jsonPayload},
 * and sar-infra's {@code monitoring/} turns the events into metrics, a dashboard and alerts (docs/metrics.md).
 * <p>
 * Not a logger call: slf4j-simple puts a text prefix before the message, which stops Cloud Logging from parsing it.
 * The line is built as a Jackson tree, so the native image needs no reflection hints.
 * <p>
 * Events must not hold personal data: no user id, email, URL, host or exception message. The trace links an event to
 * its request log. The application's own text lines have no trace; find them by time.
 */
@Slf4j
final class UsageLog {

    static final String INFO = "INFO";
    static final String WARNING = "WARNING";
    /** Every event of this severity sends an alert email. */
    static final String ERROR = "ERROR";

    private static final String TRACE_HEADER = "X-Cloud-Trace-Context";

    private UsageLog() {
    }

    static ObjectNode event(String name) {
        return JsonNodeFactory.instance.objectNode().put("event", name);
    }

    /** Never throws: it runs after the save, whose result must reach the caller. */
    static void print(ObjectNode event, String severity) {
        try {
            write(event, severity);
        } catch (RuntimeException e) {
            log.warn("Could not print a usage event: {}", e.toString());
        }
    }

    private static void write(ObjectNode event, String severity) {
        event.put("severity", severity);
        String trace = trace(System.getenv("GOOGLE_CLOUD_PROJECT"), traceHeader());
        if (trace != null) {
            event.put("logging.googleapis.com/trace", trace);
        }
        System.out.println(event);
    }

    /** The trace name Cloud Logging uses for the request, or null outside Cloud Run. */
    static String trace(String project, String header) {
        if (project == null || project.isBlank() || header == null) {
            return null;
        }
        String id = header.split("[/;]", 2)[0];
        return id.matches("[0-9a-fA-F]{32}") ? "projects/" + project + "/traces/" + id : null;
    }

    private static String traceHeader() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                ? attributes.getRequest().getHeader(TRACE_HEADER) : null;
    }
}
