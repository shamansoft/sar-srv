package net.shamansoft.cookbook;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import net.shamansoft.cookbook.dto.ErrorResponse;
import net.shamansoft.cookbook.entitlement.EntitlementOutcome;
import net.shamansoft.cookbook.entitlement.EntitlementResult;
import net.shamansoft.cookbook.entitlement.Operation;
import net.shamansoft.cookbook.entitlement.QuotaWindow;
import net.shamansoft.cookbook.entitlement.UserTier;
import net.shamansoft.cookbook.entitlement.dto.QuotaErrorResponse;
import net.shamansoft.cookbook.service.gemini.GeminiExtractionResult;
import net.shamansoft.cookbook.service.gemini.GeminiRequest;
import net.shamansoft.cookbook.validation.FolderNameValidator;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.TypeReference;
import org.springframework.aot.hint.annotation.ReflectiveRuntimeHintsRegistrar;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.util.ClassUtils;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test to validate native image build configuration for Spring Boot 4 and GraalVM 25+.
 * These tests verify that the configuration is correct for native image compilation,
 * which will be validated in the CI/CD pipeline on x86-64-v3 hardware.
 * <p>
 * Note: Actual native image builds cannot be performed locally on Apple Silicon/ARM due to
 * GraalVM 25 container requiring x86-64-v3 CPU support. Native builds are tested in CI/CD.
 */
class NativeImageConfigurationTest {

    private static final String REQUIRED_GRAALVM_VERSION = "25";

    /**
     * Gets the project root directory (sar-srv) by traversing up from the current working directory.
     */
    private Path getProjectRoot() {
        Path currentPath = Paths.get("").toAbsolutePath();
        if (currentPath.endsWith("extractor")) {
            return currentPath.getParent();
        }
        return currentPath;
    }

    @Test
    void graalvmBuildConfig_shouldBeConfiguredInBuildGradle() throws IOException {
        Path projectRoot = getProjectRoot();
        Path buildGradlePath = projectRoot.resolve("extractor/build.gradle.kts");
        String content = Files.readString(buildGradlePath);

        // Verify graalvmNative configuration block exists
        assertTrue(content.contains("graalvmNative"),
                "build.gradle.kts should have graalvmNative configuration block");

        // Verify image name is set to "cookbook"
        assertTrue(content.contains("imageName.set(\"cookbook\")"),
                "build.gradle.kts should set native image name to 'cookbook'");

        // Verify resource autodetection is enabled
        assertTrue(content.contains("resources.autodetect()"),
                "build.gradle.kts should enable resource autodetection for native image");

        // Verify SLF4J initialization at build time
        assertTrue(content.contains("--initialize-at-build-time=org.slf4j"),
                "build.gradle.kts should initialize SLF4J at build time for native image");
    }

    @Test
    void reflectionConfig_shouldExistForRecipeSdk() {
        Path projectRoot = getProjectRoot();
        Path sdkReflectConfigPath = projectRoot.resolve("recipe-sdk/src/main/resources/META-INF/native-image/net.shamansoft.recipe/recipe-sdk/reflect-config.json");

        assertTrue(Files.exists(sdkReflectConfigPath),
                "Recipe SDK reflection config should exist for GraalVM native image: " + sdkReflectConfigPath);
    }

    @Test
    void dockerfileNative_shouldUseGraalVM25() throws IOException {
        Path projectRoot = getProjectRoot();
        Path dockerfilePath = projectRoot.resolve("extractor/Dockerfile.native");
        String content = Files.readString(dockerfilePath);

        // Verify GraalVM 25 base image
        assertTrue(content.contains("ghcr.io/graalvm/native-image-community:" + REQUIRED_GRAALVM_VERSION),
                "Dockerfile.native should use GraalVM " + REQUIRED_GRAALVM_VERSION);

        // Verify platform is linux/amd64
        assertTrue(content.contains("--platform=linux/amd64"),
                "Dockerfile.native should target linux/amd64 platform");
    }

    @Test
    void dockerfileNative_shouldHaveMemoryOptimization() throws IOException {
        Path projectRoot = getProjectRoot();
        Path dockerfilePath = projectRoot.resolve("extractor/Dockerfile.native");
        String content = Files.readString(dockerfilePath);

        // Verify Java memory settings for Java 25
        assertTrue(content.contains("JAVA_OPTS") && content.contains("-Xmx"),
                "Dockerfile.native should have JAVA_OPTS with heap memory settings");

        // Verify native image memory settings
        assertTrue(content.contains("NATIVE_IMAGE_OPTS") && content.contains("-J-Xmx"),
                "Dockerfile.native should have NATIVE_IMAGE_OPTS with native build memory settings");

        // Verify metaspace settings (important for Java 25)
        assertTrue(content.contains("MaxMetaspaceSize"),
                "Dockerfile.native should configure MaxMetaspaceSize for Java 25");
    }

    @Test
    void dockerfileNative_shouldUseDistrolessBaseImage() throws IOException {
        Path projectRoot = getProjectRoot();
        Path dockerfilePath = projectRoot.resolve("extractor/Dockerfile.native");
        String content = Files.readString(dockerfilePath);

        // Verify distroless base for minimal attack surface
        assertTrue(content.contains("gcr.io/distroless/base-debian12"),
                "Dockerfile.native should use distroless base image for production");
    }

    @Test
    void dockerfileNative_shouldCopyLibzDependency() throws IOException {
        Path projectRoot = getProjectRoot();
        Path dockerfilePath = projectRoot.resolve("extractor/Dockerfile.native");
        String content = Files.readString(dockerfilePath);

        // Verify libz.so.1 dependency is copied (required for native image)
        assertTrue(content.contains("libz.so.1"),
                "Dockerfile.native should copy libz.so.1 dependency for native image");
    }

    @Test
    void dockerfileNative_shouldRunNativeCompileTask() throws IOException {
        Path projectRoot = getProjectRoot();
        Path dockerfilePath = projectRoot.resolve("extractor/Dockerfile.native");
        String content = Files.readString(dockerfilePath);

        // Verify native compilation task
        assertTrue(content.contains("cookbook:nativeCompile"),
                "Dockerfile.native should run cookbook:nativeCompile task");

        // Verify target platform is specified
        assertTrue(content.contains("-Porg.graalvm.buildtools.native.targetPlatform=linux-amd64"),
                "Dockerfile.native should specify target platform for cross-compilation");
    }

    /**
     * Dockerfile.native copies the build scripts before the sources. A script applied with
     * {@code apply(from = ...)} that the image does not copy breaks the production build at
     * configuration time, and PR CI (which never builds the image) stays green.
     */
    @Test
    void dockerfileNative_shouldCopyEveryAppliedBuildScript() throws IOException {
        Path projectRoot = getProjectRoot();
        String dockerfile = Files.readString(projectRoot.resolve("extractor/Dockerfile.native"));
        java.util.regex.Pattern applyFrom = java.util.regex.Pattern.compile("apply\\(\\s*from\\s*=\\s*\"([^\"]+)\"");

        for (String module : List.of("", "extractor/", "recipe-sdk/")) {
            Path buildFile = projectRoot.resolve(module + "build.gradle.kts");
            if (!Files.exists(buildFile)) {
                continue;
            }
            java.util.regex.Matcher matcher = applyFrom.matcher(Files.readString(buildFile));
            while (matcher.find()) {
                String script = module + matcher.group(1);
                boolean copied = dockerfile.contains("COPY " + script + " ")
                        || dockerfile.contains("COPY " + module + "*.gradle.kts ");
                assertTrue(copied, "Dockerfile.native must COPY " + script + " (applied by " + module
                        + "build.gradle.kts) before running Gradle");
            }
        }
    }

    @Test
    void buildScript_shouldSupportNativeFlag() throws IOException {
        Path projectRoot = getProjectRoot();
        Path buildScriptPath = projectRoot.resolve("extractor/scripts/build.sh");
        String content = Files.readString(buildScriptPath);

        // Verify --native flag support
        assertTrue(content.contains("--native"),
                "build.sh should support --native flag");

        // Verify Dockerfile.native selection
        assertTrue(content.contains("Dockerfile.native"),
                "build.sh should use Dockerfile.native when --native flag is provided");

        // Verify memory limit configuration
        assertTrue(content.contains("MEMORY_LIMIT"),
                "build.sh should support configurable memory limit for native builds");
    }

    @Test
    void buildScript_shouldUseCorrectDockerBuildContext() throws IOException {
        Path projectRoot = getProjectRoot();
        Path buildScriptPath = projectRoot.resolve("extractor/scripts/build.sh");
        String content = Files.readString(buildScriptPath);

        // Verify multi-project build context (must be project root for settings.gradle)
        assertTrue(content.contains("cd ../"),
                "build.sh should change to project root for multi-module build context");

        // Verify correct Dockerfile path with extractor/ prefix
        assertTrue(content.contains("extractor/Dockerfile.native") || content.contains("-f $DOCKERFILE"),
                "build.sh should use correct Dockerfile path from project root");
    }

    @Test
    void cicdPipeline_shouldBuildNativeImage() throws IOException {
        Path projectRoot = getProjectRoot();
        Path workflowPath = projectRoot.resolve(".github/workflows/deploy.yml");
        String content = Files.readString(workflowPath);

        // Verify native image build in CI/CD
        assertTrue(content.contains("--native") || content.contains("Dockerfile.native"),
                "deploy.yml should build native image in CI/CD pipeline");

        // Verify Docker buildx is used (supports multi-platform)
        assertTrue(content.contains("docker buildx") || content.contains("build.sh"),
                "deploy.yml should use docker buildx for native image builds");
    }

    @Test
    void cicdPipeline_shouldTargetLinuxAmd64Platform() throws IOException {
        Path projectRoot = getProjectRoot();
        Path workflowPath = projectRoot.resolve(".github/workflows/deploy.yml");
        String content = Files.readString(workflowPath);

        // Verify linux/amd64 platform target (required for Cloud Run)
        assertTrue(content.contains("linux/amd64") || content.contains("build.sh"),
                "deploy.yml should target linux/amd64 platform for Cloud Run deployment");
    }

    /**
     * Runs the reflective processors Spring AOT runs on bean classes ({@code @JsonBindingHints},
     * {@code @RegisterReflection}, {@code @ExceptionHandler} return types, ...) and returns the hints.
     */
    private RuntimeHints aotReflectionHintsForBeans() {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(true);
        Class<?>[] beanClasses = scanner.findCandidateComponents("net.shamansoft.cookbook").stream()
                .map(BeanDefinition::getBeanClassName)
                .map(name -> ClassUtils.resolveClassName(name, getClass().getClassLoader()))
                .toArray(Class<?>[]::new);
        RuntimeHints hints = new RuntimeHints();
        new ReflectiveRuntimeHintsRegistrar().registerRuntimeHints(hints, beanClasses);
        return hints;
    }

    @Test
    void reflectionHints_shouldCoverAllJacksonDeserializationTargets() {
        RuntimeHints hints = aotReflectionHintsForBeans();

        ClassPathScanningCandidateComponentProvider scanner =
                new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(JsonIgnoreProperties.class));

        List<String> missing = scanner.findCandidateComponents("net.shamansoft.cookbook")
                .stream()
                .map(BeanDefinition::getBeanClassName)
                .filter(name -> !RuntimeHintsPredicates.reflection().onType(TypeReference.of(name)).test(hints))
                .sorted()
                .toList();

        assertTrue(missing.isEmpty(),
                "Classes annotated with @JsonIgnoreProperties have no reflection hints for the native image.\n"
                        + "Add them to @JsonBindingHints (or @RegisterReflectionForBinding) on the bean that "
                        + "reads or writes them: " + missing);
    }

    @Test
    void reflectionHints_shouldCoverJsonBodiesAndNestedTypes() throws NoSuchMethodException {
        RuntimeHints hints = aotReflectionHintsForBeans();

        // Error bodies: CookbookExceptionHandler must declare ResponseEntity<ErrorResponse>, not <Object>.
        assertTrue(RuntimeHintsPredicates.reflection()
                        .onMethodInvocation(ErrorResponse.class.getMethod("getMessage")).test(hints),
                "ErrorResponse getters must be registered (exception handler return types)");
        assertTrue(RuntimeHintsPredicates.reflection()
                        .onMethodInvocation(ErrorResponse.ValidationError.class.getMethod("getField")).test(hints),
                "ErrorResponse.ValidationError getters must be registered (nested property type)");
        // Nested request type reached only through GeminiRequest.GenerationConfig.thinkingConfig.
        assertTrue(RuntimeHintsPredicates.reflection()
                        .onMethodInvocation(GeminiRequest.ThinkingConfig.class.getMethod("getThinkingBudget"))
                        .test(hints),
                "GeminiRequest.ThinkingConfig getters must be registered (nested property type)");
        assertTrue(RuntimeHintsPredicates.reflection()
                        .onMethodInvocation(QuotaErrorResponse.class.getMethod("resetsAt")).test(hints),
                "QuotaErrorResponse accessors must be registered");
        for (Class<?> type : List.of(EntitlementResult.class, QuotaWindow.class, Operation.class,
                UserTier.class, EntitlementOutcome.class, GeminiExtractionResult.class)) {
            assertTrue(RuntimeHintsPredicates.reflection().onType(type)
                            .withMemberCategories(MemberCategory.INVOKE_DECLARED_METHODS).test(hints),
                    type.getName() + " must keep its declared-method registration");
        }
    }

    @Test
    void reflectionHints_shouldLetHibernateValidatorCreateConstraintValidators() throws NoSuchMethodException {
        RuntimeHints hints = aotReflectionHintsForBeans();

        assertTrue(RuntimeHintsPredicates.reflection()
                        .onConstructorInvocation(FolderNameValidator.class.getDeclaredConstructor()).test(hints),
                "FolderNameValidator's no-arg constructor must be registered for Hibernate Validator");
    }

    @Test
    void staticReflectConfig_shouldNotListApplicationClasses() throws IOException {
        // Application classes are registered with type-safe hints next to the code that needs them.
        // A string class name in JSON goes stale silently when a class is renamed or moved.
        Path nativeImageDir = getProjectRoot().resolve("extractor/src/main/resources/META-INF/native-image");
        try (Stream<Path> files = Files.walk(nativeImageDir)) {
            List<Path> offenders = files
                    .filter(path -> path.toString().endsWith(".json"))
                    .filter(path -> readUnchecked(path).contains("net.shamansoft"))
                    .toList();
            assertTrue(offenders.isEmpty(),
                    "Register application classes with @JsonBindingHints / @RegisterReflection instead of JSON: "
                            + offenders);
        }
    }

    private static String readUnchecked(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @Test
    void proxyConfig_shouldExist() throws IOException {
        Path projectRoot = getProjectRoot();
        Path proxyConfigPath = projectRoot.resolve("extractor/src/main/resources/META-INF/native-image/proxy-config.json");

        assertTrue(Files.exists(proxyConfigPath),
                "proxy-config.json should exist: " + proxyConfigPath);
        // RecipeService is a class proxy (CGLIB), not a JDK dynamic proxy — no interface entries needed
        String content = Files.readString(proxyConfigPath).trim();
        assertTrue(content.equals("[]"),
                "proxy-config.json should be an empty array (entitlement classes use CGLIB, not JDK proxy)");
    }
}
