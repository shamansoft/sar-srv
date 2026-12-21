package net.shamansoft.cookbook.architecture;

import com.google.cloud.firestore.BulkWriter;
import com.google.cloud.firestore.CollectionReference;
import com.google.cloud.firestore.DocumentReference;
import com.google.cloud.firestore.DocumentSnapshot;
import com.google.cloud.firestore.FieldPath;
import com.google.cloud.firestore.QuerySnapshot;
import com.google.cloud.firestore.SetOptions;
import com.google.cloud.firestore.Transaction;
import com.google.cloud.firestore.UpdateBuilder;
import com.google.cloud.firestore.WriteBatch;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.AccessTarget.CodeUnitAccessTarget;
import com.tngtech.archunit.core.domain.JavaAccess;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Forbids Firestore's reflective object mapping in production code.
 * <p>
 * Firestore's {@code CustomClassMapper} reads and writes POJOs through reflection. The JVM tests
 * pass, but the GraalVM native image fails at runtime unless every mapped class has reflection
 * metadata: {@code DocumentReference.set(StoredRecipe)} failed in production with
 * "No properties to serialize found on class StoredRecipe" on every cache miss (#119).
 * Read and write {@code Map<String, Object>} instead, as the repositories and
 * {@code repository.Transformer} do. The {@code Map} overloads stay allowed, but the values inside
 * the map must be plain types (String, Number, Boolean, Timestamp, List, Map, ...): Firestore maps a
 * nested POJO value reflectively too. The rule cannot see that, nor POJO arguments to
 * {@code update(field, value, ...)}, query filters or {@code FieldValue.arrayUnion}; the native
 * reflection gate in CI ({@code nativeReflectionCheck}) is the backstop for those.
 * <p>
 * Method references ({@code doc::set}) are checked as well as calls.
 */
class FirestoreObjectMappingRuleTest {

    /** Writes whose {@code Object} parameter is mapped through {@code CustomClassMapper}. */
    private static final Set<String> POJO_WRITE_METHODS = Set.of("set", "create", "add");
    private static final List<Class<?>> WRITERS = List.of(
            DocumentReference.class, CollectionReference.class,
            UpdateBuilder.class /* Transaction, WriteBatch */, BulkWriter.class);

    static final DescribedPredicate<JavaAccess<?>> FIRESTORE_OBJECT_MAPPING = DescribedPredicate.describe(
            "Firestore reflective object mapping (POJO set/create/add, toObject, toObjects, get(field, Class))",
            FirestoreObjectMappingRuleTest::isObjectMapping);

    static final ArchRule NO_FIRESTORE_OBJECT_MAPPING = noClasses()
            .should().accessTargetWhere(FIRESTORE_OBJECT_MAPPING)
            .because("Firestore maps POJOs by reflection, which fails in the native image without "
                    + "reflection metadata; read and write Map<String, Object> instead (see #119)");

    private static boolean isObjectMapping(JavaAccess<?> access) {
        // Method calls and method references; field accesses are irrelevant.
        if (!(access.getTarget() instanceof CodeUnitAccessTarget target)) {
            return false;
        }
        JavaClass owner = target.getOwner();
        String name = target.getName();
        List<JavaClass> params = target.getRawParameterTypes();

        if (POJO_WRITE_METHODS.contains(name) && WRITERS.stream().anyMatch(owner::isAssignableTo)) {
            // set(Object), set(DocumentReference, Object, SetOptions), add(Object), ...;
            // the Map<String, Object> overloads have no parameter of type Object.
            return params.stream().anyMatch(type -> type.isEquivalentTo(Object.class));
        }
        if (owner.isAssignableTo(DocumentSnapshot.class)) {
            // toObject(Class) and get(String | FieldPath, Class) map the document into a POJO.
            return name.equals("toObject")
                    || (name.equals("get") && params.stream().anyMatch(type -> type.isEquivalentTo(Class.class)));
        }
        return owner.isAssignableTo(QuerySnapshot.class) && name.equals("toObjects");
    }

    @Test
    void productionCodeDoesNotUseFirestoreObjectMapping() {
        JavaClasses productionClasses = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("net.shamansoft");

        NO_FIRESTORE_OBJECT_MAPPING.check(productionClasses);
    }

    @Test
    void ruleFlagsEveryObjectMappingOverloadAndAllowsMaps() {
        JavaClasses fixture = new ClassFileImporter().importClasses(FirestoreCalls.class);

        List<String> violations = NO_FIRESTORE_OBJECT_MAPPING.evaluate(fixture).getFailureReport().getDetails();

        assertThat(violations).hasSize(13);
        assertThat(violations).noneMatch(line -> line.contains("allowedMapCalls"));
    }

    /** Calls Firestore the forbidden and the allowed way; only compiled and imported, never run. */
    @SuppressWarnings("unused")
    private static final class FirestoreCalls {

        void forbiddenObjectCalls(DocumentReference doc, CollectionReference collection, Transaction tx,
                                  WriteBatch batch, BulkWriter bulk, DocumentSnapshot snapshot,
                                  QuerySnapshot query, Object pojo) {
            doc.set(pojo);
            doc.set(pojo, SetOptions.merge());
            doc.create(pojo);
            collection.add(pojo);
            tx.set(doc, pojo);
            tx.create(doc, pojo);
            batch.set(doc, pojo, SetOptions.merge());
            bulk.set(doc, pojo);
            snapshot.toObject(Object.class);
            snapshot.get("field", Object.class);
            snapshot.get(FieldPath.of("field"), Object.class);
            query.toObjects(Object.class);
            Function<Object, ?> setByReference = doc::set;
        }

        void allowedMapCalls(DocumentReference doc, CollectionReference collection, Transaction tx,
                             WriteBatch batch, DocumentSnapshot snapshot, Map<String, Object> data) {
            doc.set(data);
            doc.set(data, SetOptions.merge());
            doc.create(data);
            doc.update(data);
            collection.add(data);
            tx.set(doc, data);
            tx.create(doc, data);
            batch.set(doc, data, SetOptions.merge());
            snapshot.getData();
            snapshot.get("field");
            snapshot.getString("field");
        }
    }
}
