package net.shamansoft.cookbook.support;

import com.google.cloud.firestore.Firestore;
import com.google.cloud.firestore.FirestoreOptions;
import org.testcontainers.containers.FirestoreEmulatorContainer;
import org.testcontainers.utility.DockerImageName;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * One Firestore emulator per test JVM, shared by every integration test class in it.
 *
 * <p>The container starts the first time a test asks for {@link #endpoint()} or a client, and is never
 * stopped here: Testcontainers' Ryuk sidecar removes it when the JVM exits. Starting it once instead of
 * once per class is most of the integration-test run time saved.
 *
 * <p>Test classes stay isolated by project: the emulator keeps each project ID's data apart, and
 * {@link #projectId(Class)} gives every class its own, so nothing a class writes (including async
 * writes that land after it finishes) reaches another class. A class starts with an empty database
 * because Gradle runs each class once per JVM; running the same class twice in one JVM (for example
 * from an IDE) sees the first run's data. Isolating tests within a class is still the class's job.
 */
public final class FirestoreEmulator {

    private FirestoreEmulator() {
    }

    /** Holds the container so that only the methods that need it start Docker, not {@link #projectId}. */
    private static final class Container {
        static final FirestoreEmulatorContainer INSTANCE = start();

        private static FirestoreEmulatorContainer start() {
            FirestoreEmulatorContainer container = new FirestoreEmulatorContainer(
                    DockerImageName.parse("gcr.io/google.com/cloudsdktool/google-cloud-cli:emulators"));
            try {
                container.start();
            } catch (RuntimeException e) {
                throw new IllegalStateException(
                        "Integration tests need Docker to start the Firestore emulator: " + e.getMessage(), e);
            }
            return container;
        }
    }

    /** The emulator's {@code host:port}. */
    public static String endpoint() {
        return Container.INSTANCE.getEmulatorEndpoint();
    }

    public static boolean isRunning() {
        return Container.INSTANCE.isRunning();
    }

    /**
     * The project ID that keeps the given test class's data apart from every other class: {@code it-}
     * plus a hash of the class name. Short and valid as a GCP project ID (lowercase, at most 30
     * characters), and distinct for names that a character mapping would merge. Pure: starts nothing.
     */
    public static String projectId(Class<?> testClass) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest(testClass.getName().getBytes(StandardCharsets.UTF_8));
            return "it-" + HexFormat.of().formatHex(hash, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A new client for the given test class's project on the shared emulator. The caller closes it. */
    public static Firestore client(Class<?> testClass) {
        return client(projectId(testClass));
    }

    /**
     * A new client for the given project on the shared emulator. The caller closes it.
     * {@code setEmulatorHost} (not {@code setHost}) pins the container's address, so an exported
     * {@code FIRESTORE_EMULATOR_HOST} cannot redirect the tests, and it always uses plaintext with no
     * credentials, whatever host name Docker reports.
     */
    public static Firestore client(String projectId) {
        return FirestoreOptions.newBuilder()
                .setProjectId(projectId)
                .setEmulatorHost(endpoint())
                .build()
                .getService();
    }
}
