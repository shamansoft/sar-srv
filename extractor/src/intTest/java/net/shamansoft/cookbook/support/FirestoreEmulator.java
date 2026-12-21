package net.shamansoft.cookbook.support;

import com.google.auth.oauth2.GoogleCredentials;
import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.FirestoreOptions;
import org.testcontainers.containers.FirestoreEmulatorContainer;
import org.testcontainers.utility.DockerImageName;

import java.util.Locale;

/**
 * One Firestore emulator per test JVM, shared by every integration test class in it.
 *
 * <p>The container starts the first time a test class touches this holder and is never stopped here:
 * Testcontainers' Ryuk sidecar removes it when the JVM exits. Starting it once instead of once per
 * class is most of the integration-test run time saved.
 *
 * <p>Test classes stay isolated by project: the emulator keeps each project ID's data apart, and
 * {@link #projectId(Class)} gives every class its own, so a class starts with an empty database and
 * nothing it writes (including async writes that land after it finishes) reaches another class.
 * Isolating tests within a class is still the class's job.
 */
public final class FirestoreEmulator {

    private static final FirestoreEmulatorContainer CONTAINER = new FirestoreEmulatorContainer(
            DockerImageName.parse("gcr.io/google.com/cloudsdktool/google-cloud-cli:emulators"));

    static {
        CONTAINER.start();
    }

    private FirestoreEmulator() {
    }

    /** The emulator's {@code host:port}. */
    public static String endpoint() {
        return CONTAINER.getEmulatorEndpoint();
    }

    public static boolean isRunning() {
        return CONTAINER.isRunning();
    }

    /** The project ID that keeps the given test class's data apart from every other class. */
    public static String projectId(Class<?> testClass) {
        return testClass.getName().toLowerCase(Locale.ROOT).replace('.', '-').replace('$', '-');
    }

    /** A new client for the given test class's project on the shared emulator. The caller closes it. */
    public static Firestore client(Class<?> testClass) {
        return client(projectId(testClass));
    }

    /** A new client for the given project on the shared emulator. The caller closes it. */
    public static Firestore client(String projectId) {
        return FirestoreOptions.newBuilder()
                .setProjectId(projectId)
                .setHost(endpoint())
                .setCredentials(GoogleCredentials.newBuilder().build())
                .build()
                .getService();
    }
}
