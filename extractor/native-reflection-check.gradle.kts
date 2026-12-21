// Native reflection gate.
//
// Production runs as a GraalVM native image, where reflection works only on members that have
// reachability metadata. The JVM tests cannot notice a gap. This gate runs the integration tests
// on a GraalVM JDK with the native-image tracing agent, which records every reflective access the
// application makes, and fails when an access to a net.shamansoft.* type is not covered by the
// metadata the native build will have:
//   - the static configs in src/main/resources/META-INF/native-image of this module and recipe-sdk
//   - the hints Spring AOT generates (processAot: @JsonBindingHints, @RegisterReflection*,
//     controller and @ConfigurationProperties binding, bean definitions, ...)
//
// Run locally (needs a GraalVM 25 JDK):
//   ./gradlew :cookbook:nativeReflectionCheck -PgraalHome=/path/to/graalvm
// Without -PgraalHome, intTest runs on the toolchain JDK as usual.

import groovy.json.JsonSlurper
import java.lang.reflect.Modifier
import java.net.URLClassLoader

val graalHome: String? = (findProperty("graalHome") as String?)?.takeIf { it.isNotBlank() }
val agentOutputDir = layout.buildDirectory.dir("native-agent/intTest")
val aotResourcesDir = layout.buildDirectory.dir("generated/aotResources")
val aotSourcesDir = layout.buildDirectory.dir("generated/aotSources")
val staticMetadataDirs = listOf(
    file("src/main/resources/META-INF/native-image"),
    rootProject.file("recipe-sdk/src/main/resources/META-INF/native-image"),
)
val intTestSourceDir = file("src/intTest/java")
val sourceSets = the<SourceSetContainer>()

val nativeReflectionCheck = tasks.register("nativeReflectionCheck") {
    group = "verification"
    description = "Runs intTest with the GraalVM tracing agent and fails on reflection that native metadata misses."
    dependsOn("intTest", "processAot")
    // files(), not dir(): a missing directory must reach the check's own "did intTest run with the agent?" error.
    inputs.files(agentOutputDir)
    inputs.dir(aotResourcesDir)
    inputs.files(staticMetadataDirs)
    doLast { checkNativeReflection() }
}

// -PgraalHome switches intTest to the GraalVM JDK with the tracing agent. It is a project property,
// not GRAALVM_HOME, so that a plain `intTest` never changes JVM because of the environment.
if (graalHome != null) {
    val java = File(graalHome, "bin/java")
    tasks.named<Test>("intTest") {
        javaLauncher.set(null as JavaLauncher?)
        executable = java.absolutePath
        val outDir = agentOutputDir.get().asFile
        outputs.dir(outDir)
        doFirst {
            if (!java.canExecute()) throw GradleException("No executable $java (graalHome=$graalHome)")
            outDir.deleteRecursively()
        }
        // {pid}: one directory per test JVM, so parallel forks do not overwrite each other.
        jvmArgs("-agentlib:native-image-agent=config-output-dir=${outDir}/{pid}")
    }
}

// Fail before running the tests when the gate cannot work.
gradle.taskGraph.whenReady {
    if (hasTask(nativeReflectionCheck.get()) && graalHome == null) throw GradleException(
        "nativeReflectionCheck needs a GraalVM JDK: pass -PgraalHome=/path/to/graalvm (for example -PgraalHome=\"\$GRAALVM_HOME\").")
}

/** A reflective member: a method or constructor (with parameter types if known) or a field. */
data class Member(val kind: String, val name: String, val params: List<String>?) {
    override fun toString() = if (kind == "field") name else "$name(${params?.joinToString(", ") ?: "..."})"
}

/** What metadata registers for one type: explicit members plus all-member flags. */
class Registration {
    val members = mutableSetOf<Member>()
    val flags = mutableSetOf<String>()
}

@Suppress("UNCHECKED_CAST")
fun reflectionEntries(file: File): List<Map<String, Any?>> {
    val json = JsonSlurper().parse(file)
    return when (json) {
        is List<*> -> json as List<Map<String, Any?>>            // legacy reflect-config.json
        is Map<*, *> -> (json["reflection"] as List<Map<String, Any?>>?) ?: emptyList()
        else -> emptyList()
    }
}

/** Type key of an entry: a class name, or "proxy:[interfaces]" for a dynamic proxy. */
fun typeKey(entry: Map<String, Any?>): String? = when (val t = entry["type"] ?: entry["name"]) {
    is String -> t
    is Map<*, *> -> (t["proxy"] as List<*>?)?.let { "proxy:$it" }
    else -> null
}

@Suppress("UNCHECKED_CAST")
fun membersOf(entry: Map<String, Any?>): List<Member> =
    ((entry["methods"] as List<Map<String, Any?>>?) ?: emptyList()).map {
        val name = it["name"] as String
        Member(if (name == "<init>") "constructor" else "method", name, it["parameterTypes"] as List<String>?)
    } + ((entry["fields"] as List<Map<String, Any?>>?) ?: emptyList()).map { Member("field", it["name"] as String, null) }

/**
 * Boolean flags of an entry: all-member flags (allDeclaredMethods, ...), query flags
 * (queryAllDeclaredMethods, ...), and capabilities such as unsafeAllocated, serializable, jniAccessible.
 */
fun flagsOf(entry: Map<String, Any?>): Set<String> = entry.filterValues { it == true }.keys.toSet()

/** A registration flag that satisfies an observed flag: itself, or for query* the matching all* flag. */
fun flagCovered(observed: String, registered: Set<String>): Boolean =
    observed in registered ||
        (observed.startsWith("queryAll") && "all" + observed.removePrefix("queryAll") in registered)

fun checkNativeReflection() {
    // 1. Registered metadata: static configs (both modules) + Spring AOT output.
    val registered = mutableMapOf<String, Registration>()
    val metadataFiles = (staticMetadataDirs + aotResourcesDir.get().asFile)
        .filter { it.isDirectory }
        .flatMap { dir -> dir.walkTopDown().filter { it.name == "reflect-config.json" || it.name == "reachability-metadata.json" } }
    for (file in metadataFiles) for (entry in reflectionEntries(file)) {
        val type = typeKey(entry) ?: continue
        val reg = registered.getOrPut(type) { Registration() }
        reg.members += membersOf(entry)
        reg.flags += flagsOf(entry)
    }

    // 2. Reflection the application performed while the integration tests ran.
    val agentFiles = agentOutputDir.get().asFile.walkTopDown().filter { it.name == "reachability-metadata.json" }.toList()
    if (agentFiles.isEmpty()) throw GradleException("No agent output under ${agentOutputDir.get()}: did intTest run with the agent?")
    val observed = mutableMapOf<String, MutableSet<Member>>()
    val observedFlags = mutableMapOf<String, MutableSet<String>>()
    for (file in agentFiles) for (entry in reflectionEntries(file)) {
        val type = typeKey(entry) ?: continue
        observed.getOrPut(type) { mutableSetOf() } += membersOf(entry)
        observedFlags.getOrPut(type) { mutableSetOf() } += flagsOf(entry)
    }

    // 3. Noise filters. Each one drops accesses that the native image does not make or that the
    //    native build already covers by other means.
    val mainClassDirs = (sourceSets["main"].output.classesDirs + project(":recipe-sdk").the<SourceSetContainer>()["main"].output.classesDirs)
        .filter { it.isDirectory }
    fun isMainClass(type: String): Boolean {
        val outer = type.removeSuffix("[]").substringBefore('$')
        return mainClassDirs.any { File(it, outer.replace('.', '/') + ".class").isFile }
    }
    // Beans that AOT instantiates with generated code (X__BeanDefinitions): on the JVM Spring calls
    // their constructors reflectively, in the native image it calls `new`. If a bean needs a
    // reflective constructor (non-public), AOT registers it and it is covered anyway.
    val aotBeanTypes = aotSourcesDir.get().asFile.walkTopDown()
        .filter { it.name.endsWith("__BeanDefinitions.java") }
        .map { it.relativeTo(aotSourcesDir.get().asFile).path.removeSuffix("__BeanDefinitions.java").replace(File.separatorChar, '.') }
        .toSet()
    // Types the integration tests mock or spy (@MockitoBean, @MockitoSpyBean). Mockito's inline mock
    // maker instruments them, and the instrumented methods look up their own Method objects
    // reflectively. Production never runs that code.
    val mockedTypes = mockedTypesInIntegrationTests()

    val ignored = sortedMapOf<String, Int>()
    fun ignore(reason: String) { ignored[reason] = (ignored[reason] ?: 0) + 1 }
    val missing = sortedMapOf<String, MutableList<String>>()
    val unregisteredTypeOnly = sortedSetOf<String>()
    var checked = 0
    val loader by lazy {
        URLClassLoader(sourceSets["main"].runtimeClasspath.map { it.toURI().toURL() }.toTypedArray(),
            ClassLoader.getPlatformClassLoader())
    }

    for ((type, members) in observed) {
        if (type.startsWith("proxy:")) {
            if ("net.shamansoft." !in type) continue
            if (type !in registered) missing.getOrPut(type) { mutableListOf() } += "dynamic proxy"
            continue
        }
        if (!type.startsWith("net.shamansoft.")) continue           // JDK and libraries: their own metadata
        if ("$$" in type) { ignore("Spring CGLIB classes (generated and registered by AOT)"); continue }
        if (!isMainClass(type)) { ignore("test classes"); continue }
        val reg = registered[type]
        // Flags the application needed (a bulk getDeclaredMethods() query, unsafe allocation,
        // serialization, JNI): the registration must carry the same capability. A flagged entry is
        // never "type-only", even with no members listed.
        val flags = observedFlags[type].orEmpty()
        for (flag in flags) {
            checked++
            if (reg == null || !flagCovered(flag, reg.flags)) missing.getOrPut(type) { mutableListOf() } += "flag $flag"
        }
        if (members.isEmpty() && flags.isEmpty()) {
            // A type-only entry (Class.forName, getClass, annotation and hierarchy lookups): on the
            // JVM it comes from component scanning and bean-definition introspection, which AOT
            // performs at build time. Only member access fails at runtime in the native image.
            // Unregistered ones are listed (not failed) so that a new Class.forName need is visible.
            ignore("type-only entries (no member accessed)")
            if (reg == null) unregisteredTypeOnly += type
            continue
        }
        for (member in members) {
            if (member.kind == "constructor" && type in aotBeanTypes) { ignore("bean constructors (AOT instantiates beans directly)"); continue }
            if (member.kind == "method" && type in mockedTypes) { ignore("methods of types mocked/spied in intTest ($type)"); continue }
            checked++
            if (reg == null || !covers(reg, type, member, loader)) {
                missing.getOrPut(type) { mutableListOf() } += member.toString()
            }
        }
    }

    logger.lifecycle("Native reflection check: ${agentFiles.size} agent file(s), ${metadataFiles.size} metadata file(s), " +
        "$checked net.shamansoft.* member accesses checked.")
    ignored.forEach { (reason, count) -> logger.lifecycle("  ignored $count: $reason") }
    if (unregisteredTypeOnly.isNotEmpty()) {
        logger.warn("  warning: ${unregisteredTypeOnly.size} type-only lookups have no registration. Harmless when AOT " +
            "resolves them at build time; a Class.forName on one of these fails in the native image:\n" +
            unregisteredTypeOnly.joinToString("\n") { "    $it" })
    }
    if (missing.isNotEmpty()) {
        val report = missing.entries.joinToString("\n") { (type, list) -> "  $type: ${list.sorted().joinToString(", ")}" }
        throw GradleException(
            "Reflection the native image would not allow (${missing.values.sumOf { it.size }} members):\n$report\n\n" +
            "The integration tests reflected on these members on the JVM, but no native metadata covers them,\n" +
            "so the same code fails in production. Usually Jackson or Firestore maps a type without hints:\n" +
            "add it to @JsonBindingHints on the bean that reads or writes it (see AGENT_GUIDE.md,\n" +
            "\"Adding Reflection Metadata\"), or stop mapping it reflectively.")
    }
    logger.lifecycle("Native reflection check passed.")
}

/** Does the registration cover the member? All-member flags are checked against the real modifiers. */
fun covers(reg: Registration, type: String, member: Member, loader: ClassLoader): Boolean {
    if (reg.members.any { it.kind == member.kind && it.name == member.name && (it.params == null || member.params == null || it.params == member.params) }) return true
    val (declared, public) = when (member.kind) {
        "field" -> "allDeclaredFields" to "allPublicFields"
        "constructor" -> "allDeclaredConstructors" to "allPublicConstructors"
        else -> "allDeclaredMethods" to "allPublicMethods"
    }
    if (declared in reg.flags) return true
    if (public !in reg.flags) return false
    // allPublic* covers only public members; look the member up to see whether it is public.
    val cls = try { Class.forName(type, false, loader) } catch (e: Throwable) { return false }
    val modifiers = try {
        when (member.kind) {
            "field" -> cls.fields.firstOrNull { it.name == member.name }?.modifiers
            "constructor" -> cls.constructors.firstOrNull { member.params == null || it.parameterTypes.map { p -> p.typeName } == member.params }?.modifiers
            else -> cls.methods.firstOrNull { it.name == member.name && (member.params == null || it.parameterTypes.map { p -> p.typeName } == member.params) }?.modifiers
        }
    } catch (e: Throwable) { null }
    return modifiers != null && Modifier.isPublic(modifiers)
}

/** Fully qualified types of fields annotated @MockitoBean or @MockitoSpyBean in the intTest sources. */
fun mockedTypesInIntegrationTests(): Set<String> {
    val field = Regex("""@Mockito(?:Spy)?Bean\b(?:\([^)]*\))?\s+(?:(?:private|protected|public|final)\s+)*([A-Z]\w*)(?:<[^>]*>)?\s+\w+\s*;""")
    val result = mutableSetOf<String>()
    intTestSourceDir.walkTopDown().filter { it.extension == "java" }.forEach { source ->
        val text = source.readText()
        val pkg = Regex("""^package\s+([\w.]+);""", RegexOption.MULTILINE).find(text)?.groupValues?.get(1)
        for (match in field.findAll(text)) {
            val simple = match.groupValues[1]
            val imported = Regex("""^import\s+([\w.]+\.$simple);""", RegexOption.MULTILINE).find(text)?.groupValues?.get(1)
            result += imported ?: listOfNotNull(pkg, simple).joinToString(".")
        }
    }
    return result
}
