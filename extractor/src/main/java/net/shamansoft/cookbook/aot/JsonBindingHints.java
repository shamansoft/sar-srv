package net.shamansoft.cookbook.aot;

import org.springframework.aot.hint.BindingReflectionHintsRegistrar;
import org.springframework.aot.hint.MemberCategory;
import org.springframework.aot.hint.ReflectionHints;
import org.springframework.aot.hint.annotation.Reflective;
import org.springframework.aot.hint.annotation.ReflectiveProcessor;
import org.springframework.core.annotation.AnnotatedElementUtils;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.AnnotatedElement;

/**
 * Registers types that Jackson reads or writes at runtime, for the GraalVM native image.
 * <p>
 * Put it on the Spring bean that serializes the types (class or method). Spring AOT
 * ({@code processAot}) picks it up from bean classes, like {@code @RegisterReflectionForBinding}.
 * For each listed type it registers:
 * <ul>
 *   <li>Spring's binding hints ({@link BindingReflectionHintsRegistrar}): property accessors,
 *       recursing into property types, so nested DTOs such as
 *       {@code GeminiRequest.ThinkingConfig} are covered without being listed;</li>
 *   <li>all declared constructors, methods and fields of the listed type itself: the same
 *       flags the hand-written {@code reflect-config.json} entries used before.</li>
 * </ul>
 * Types that only need Spring's binding hints can use {@code @RegisterReflectionForBinding}.
 * {@code ./gradlew :cookbook:nativeReflectionCheck} tells you when a type is missing.
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Reflective(JsonBindingHints.Processor.class)
public @interface JsonBindingHints {

    /** Types that Jackson binds at runtime. */
    Class<?>[] value();

    /** Applies {@link JsonBindingHints} during AOT processing. */
    class Processor implements ReflectiveProcessor {

        private final BindingReflectionHintsRegistrar bindingRegistrar = new BindingReflectionHintsRegistrar();

        @Override
        public void registerReflectionHints(ReflectionHints hints, AnnotatedElement element) {
            JsonBindingHints annotation = AnnotatedElementUtils.getMergedAnnotation(element, JsonBindingHints.class);
            if (annotation == null) {
                return;
            }
            for (Class<?> type : annotation.value()) {
                bindingRegistrar.registerReflectionHints(hints, type);
                hints.registerType(type,
                        MemberCategory.INVOKE_DECLARED_CONSTRUCTORS,
                        MemberCategory.INVOKE_DECLARED_METHODS,
                        MemberCategory.ACCESS_DECLARED_FIELDS);
            }
        }
    }
}
