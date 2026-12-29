import com.github.jk1.license.filter.LicenseBundleNormalizer
import com.github.jk1.license.render.InventoryHtmlReportRenderer
import com.github.jk1.license.render.JsonReportRenderer
import com.github.jk1.license.render.ReportRenderer
import net.ltgt.gradle.errorprone.errorprone

val errorProneVersion = "2.50.0"
val nullawayVersion = "0.14.2"
val typesafeVersion = "0.3.0"

plugins {
    java
    id("org.springframework.boot") version "4.2.1"
    id("io.spring.dependency-management") version "1.1.7"
    id("org.sonarqube") version "7.5.0.8588"
    jacoco
    id("net.ltgt.errorprone") version "5.1.1"
    id("com.diffplug.spotless") version "8.0.0"
    id("com.github.jk1.dependency-license-report") version "3.1.4"
}

group = "dev.aparikh"
version = "0.0.1-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
}

extra["springAiVersion"] = "2.0.2"
// Spring Modulith 2.1.x is the line built against Spring Boot 4.1.
extra["springModulithVersion"] = "2.1.3"

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-opentelemetry")
    implementation("org.springframework.boot:spring-boot-starter-restclient")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    // Bean Validation: request input limits (search.limits.*)
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.ai:spring-ai-starter-model-anthropic")
    implementation("org.springframework.ai:spring-ai-openai")
    implementation("org.springframework.ai:spring-ai-starter-model-chat-memory-repository-jdbc")
    implementation("org.springframework.ai:spring-ai-vector-store")
    implementation("org.springframework.ai:spring-ai-vector-store-advisor")
    // Modular RAG: RetrievalAugmentationAdvisor, DocumentRetriever, DocumentJoiner
    implementation("org.springframework.ai:spring-ai-rag")
    // TypeSafe: the 'typesafe' decisions provider for RAG (search.rag.decisions.*). Pre-1.0 community
    // releases. The starter auto-configures TypeSafeClient only when spring.ai.typesafe.api-key is set;
    // JevDocumentFilter and JevDocumentReranker are in typesafe-spring-ai.
    implementation("org.springaicommunity:spring-ai-starter-typesafe:$typesafeVersion")
    implementation("org.springaicommunity:typesafe-spring-ai:$typesafeVersion")
    implementation("org.postgresql:postgresql")
    // Apache Solr client. SolrJ 10 dropped Jetty in favour of the JDK HttpClient
    // (HttpJdkSolrClient), so no Jetty artifacts or version pinning are needed.
    implementation("org.apache.solr:solr-solrj:10.1.0")

    // Swagger UI / OpenAPI documentation
    implementation("org.springdoc:springdoc-openapi-starter-webmvc-ui:3.1.1")

    // Additional Solr dependencies
    implementation("commons-io:commons-io:2.22.0")
    implementation("org.apache.commons:commons-lang3:3.21.0")

    // Spring Modulith: only the annotations (@ApplicationModule, @NamedInterface) used in
    // package-info.java. No runtime behaviour; module boundaries are verified in ModularityTests.
    implementation("org.springframework.modulith:spring-modulith-api")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.modulith:spring-modulith-starter-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.springframework.ai:spring-ai-spring-boot-testcontainers")
    testImplementation("org.springframework.ai:spring-ai-ollama")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-solr")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-ollama")
    testImplementation("org.testcontainers:testcontainers-grafana")
    testImplementation("org.awaitility:awaitility")
    testImplementation("io.micrometer:micrometer-observation-test")
    testImplementation("org.springframework.boot:spring-boot-devtools")
    testImplementation("org.springframework.boot:spring-boot-starter-actuator-test")
    testImplementation("org.springframework.boot:spring-boot-starter-restclient-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    errorprone("com.google.errorprone:error_prone_core:$errorProneVersion")
    errorprone("com.uber.nullaway:nullaway:$nullawayVersion")
}

dependencyManagement {
    imports {
        mavenBom("org.springframework.ai:spring-ai-bom:${property("springAiVersion")}")
        mavenBom("org.springframework.modulith:spring-modulith-bom:${property("springModulithVersion")}")
    }
}

tasks.withType<Test> {
    maxHeapSize = "2g"
    // Forward -Drag.* to the test JVM: the RAG evaluation tests read their options from
    // system properties. Read through a provider so the values are tracked as build inputs.
    systemProperties(providers.systemPropertiesPrefixedBy("rag.").get())
}

// Billed test runs are opt-in. Two tags mark tests that call paid model APIs whenever their key is
// exported: "rag-eval" (RagEvaluationIT, ~50 cases of real calls) and "live" (@LiveModelTest, the
// key-gated ITs). `test`, and with it `./gradlew build` and `verify`, never runs either, even with
// real keys in the shell. `liveTest` and `ragEval` run them, and only with -PallowBilledCalls=true
// (or ORG_GRADLE_PROJECT_allowBilledCalls=true); without it they fail before any test starts.
// BilledTestsAreOptInTest fails the build if a key-gated test class has neither tag.
tasks.test {
    useJUnitPlatform { excludeTags("rag-eval", "live") }
    // Belt and braces: the keyless suite never sees real model API keys, even when they are
    // exported in the shell. A test that reads a key some other way (a method-level gate,
    // assumeTrue(System.getenv(...)), getenv().getOrDefault(...)) then cannot make a billed call.
    environment.keys.removeAll(setOf("ANTHROPIC_API_KEY", "OPENAI_API_KEY", "TYPESAFE_API_KEY"))
    // GrafanaLgtmIntegrationTest provisions these files into a container: re-run it when they change.
    inputs.dir("grafana/provisioning").withPropertyName("grafanaProvisioning").withPathSensitivity(PathSensitivity.RELATIVE)
    finalizedBy(tasks.jacocoTestReport)
}

fun Test.requireBilledCallOptIn() {
    val allowed = providers.gradleProperty("allowBilledCalls").map { it.toBoolean() }.orElse(false)
    val taskName = name
    doFirst {
        if (!allowed.get()) {
            throw GradleException(
                "'$taskName' makes real, billed calls to the Anthropic/OpenAI/TypeSafe APIs. " +
                    "Ask the maintainer first, then re-run with -PallowBilledCalls=true.",
            )
        }
    }
    // Model output is not deterministic and runs are repeated on purpose; never skip as up to date.
    outputs.upToDateWhen { false }
}

tasks.register<Test>("ragEval") {
    description = "Runs the billed RAG evaluation harness (tests tagged rag-eval). Needs -PallowBilledCalls=true."
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("rag-eval") }
    requireBilledCallOptIn()
}

tasks.register<Test>("liveTest") {
    description = "Runs the tests that call paid model APIs (tag live). Needs -PallowBilledCalls=true."
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("live") }
    requireBilledCallOptIn()
}

// The one command to run before pushing: everything `build` checks (google-java-format via
// spotlessCheck, javac with Error Prone + NullAway, tests, JaCoCo, the jar) plus checkLicense.
// checkLicense stays out of `check` because the licence plugin is not configuration-cache
// compatible (see licenseReport below), so `verify` runs without the configuration cache.
tasks.register("verify") {
    description = "Runs build and checkLicense: every check this project has. Run before pushing."
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    dependsOn(tasks.build, "checkLicense")
}

tasks.withType<JavaCompile>().configureEach {
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Xlint:-processing"))
    options.errorprone.error("NullAway")
    options.errorprone.option("NullAway:JSpecifyMode", "true")
    options.errorprone.option("NullAway:AnnotatedPackages", "dev.aparikh.aipoweredsearch")
}

tasks.named<JavaCompile>("compileTestJava") {
    options.errorprone.disable("NullAway")
}

tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports {
        xml.required.set(true)
        html.required.set(true)
        csv.required.set(false)
    }
}

// SonarQube configuration
sonar {
    properties {
        property("sonar.projectKey", "ai-powered-search")
        property("sonar.projectName", "AI Powered Search")
        property("sonar.host.url", System.getenv("SONAR_HOST_URL") ?: "http://localhost:9000")
        property("sonar.token", System.getenv("SONAR_TOKEN") ?: "")
        property("sonar.java.source", "25")
        property("sonar.java.target", "25")
        property("sonar.sources", "src/main/java")
        property("sonar.tests", "src/test/java")
        property("sonar.java.binaries", "build/classes/java/main")
        property("sonar.java.test.binaries", "build/classes/java/test")
        property("sonar.coverage.jacoco.xmlReportPaths", "build/reports/jacoco/test/jacocoTestReport.xml")
        property("sonar.exclusions", "**/*Application.java,**/*Config.java,**/model/**,**/dto/**")
    }
}

// Google Java Format, enforced by `check` (and so by `build`). Run `./gradlew spotlessApply` to fix.
spotless {
    java {
        target("src/**/*.java")
        googleJavaFormat()
    }
}

// Licence inventory of everything the app ships with (runtimeClasspath).
// `./gradlew generateLicenseReport` writes build/reports/dependency-license/index.html and
// licenses.json; `./gradlew checkLicense` fails if a dependency has no licence allowed by
// config/allowed-licenses.json. LicenseBundleNormalizer maps the many spellings of each licence
// ("Apache 2", "The Apache Software License, Version 2.0", ...) to one name.
//
// licenses.json lists every licence of a module (false = not only the first). One licence per
// module is misleading: dual-licensed jars (Jakarta APIs, logback) would show only their GPL/LGPL
// option, and Solr jars show a licence from their NOTICE file instead of Apache 2.0.
//
// checkLicense is deliberately not wired into `check`: the plugin's tasks are not
// configuration-cache compatible, so every `./gradlew build` would discard the cache entry.
licenseReport {
    configurations = arrayOf("runtimeClasspath")
    filters = arrayOf(LicenseBundleNormalizer())
    renderers =
        arrayOf<ReportRenderer>(
            InventoryHtmlReportRenderer("index.html"),
            JsonReportRenderer("licenses.json", false),
        )
    allowedLicensesFile = file("config/allowed-licenses.json")
}

// Never restore these from the build cache. checkLicensePreparation swaps in its own renderers,
// so the cache key does not capture how the report was produced, and a stale cached pass could
// hide a violation. They take about a second to run.
tasks.matching { it.name in setOf("generateLicenseReport", "checkLicensePreparation", "checkLicense") }
    .configureEach { outputs.cacheIf { false } }
