// Backend build for CodeMentor AI (Spring Boot 3.5 + Spring AI 1.1).
// Spring AI 2.x requires Spring Boot 4, so 1.1.x is the newest line that matches the Boot 3 requirement (ADR-000).
plugins {
    java
    jacoco
    id("org.springframework.boot") version "3.5.16"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "dev.codementor"
version = "1.0.0"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

val springAiVersion = "1.1.8"

dependencyManagement {
    imports {
        mavenBom("org.springframework.ai:spring-ai-bom:$springAiVersion")
    }
}

dependencies {
    // Web, validation, security, JDBC, Redis, metrics
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-oauth2-resource-server")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    implementation("org.springframework.boot:spring-boot-starter-actuator")

    // Database: PostgreSQL 16 + pgvector, schema managed by Flyway
    implementation("org.flywaydb:flyway-core")
    implementation("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")

    // Spring AI: OpenAI-compatible chat client (Gemini, Groq, Ollama all speak it), local ONNX embeddings, MCP server
    implementation("org.springframework.ai:spring-ai-openai")
    implementation("org.springframework.ai:spring-ai-client-chat")
    implementation("org.springframework.ai:spring-ai-transformers") {
        // Only ONNX Runtime + the HF tokenizer are used; PyTorch engine/model zoo would add ~100 MB of unused jars.
        exclude(group = "ai.djl.pytorch")
        exclude(group = "ai.djl", module = "model-zoo")
    }
    implementation("org.springframework.ai:spring-ai-starter-mcp-server-webmvc")

    // Parsing: JavaParser for AST-aware chunking, Apache Tika for PDF/DOCX
    implementation("com.github.javaparser:javaparser-core:3.28.2")
    implementation("org.apache.tika:tika-core:3.3.3")
    implementation("org.apache.tika:tika-parser-pdf-module:3.3.3")
    implementation("org.apache.tika:tika-parser-microsoft-module:3.3.3")

    // Observability: Prometheus scrape endpoint + OpenTelemetry tracing bridge
    implementation("io.micrometer:micrometer-registry-prometheus")
    implementation("io.micrometer:micrometer-tracing-bridge-otel")
    implementation("io.opentelemetry:opentelemetry-exporter-otlp")

    // Tests: JUnit 5, Spring test, Testcontainers (Postgres+pgvector), WireMock to mock every LLM call
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.security:spring-security-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:junit-jupiter")
    testImplementation("org.testcontainers:postgresql")
    testImplementation("org.wiremock:wiremock-standalone:3.13.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-parameters", "-Xlint:deprecation"))
}

// Core modules held to >= 75% line coverage (the spec's NFR). Controllers/config are covered by integration tests.
val coreCoverage = listOf(
    "dev/codementor/ingestion/chunk/**",
    "dev/codementor/retrieval/**",
    "dev/codementor/guardrails/**",
    "dev/codementor/cache/**",
    "dev/codementor/security/ratelimit/**",
    "dev/codementor/llm/**",
    "dev/codementor/eval/RetrievalMetrics*",
    "dev/codementor/common/**"
)

tasks.jacocoTestReport {
    dependsOn(tasks.test)
    reports {
        xml.required = true
        html.required = true
    }
}

tasks.jacocoTestCoverageVerification {
    dependsOn(tasks.test)
    classDirectories.setFrom(files(classDirectories.files.map { fileTree(it) { include(coreCoverage) } }))
    violationRules {
        rule {
            limit {
                counter = "LINE"
                minimum = "0.75".toBigDecimal()
            }
        }
    }
}

tasks.check {
    dependsOn(tasks.jacocoTestCoverageVerification)
}

// ./gradlew eval  ->  runs dev.codementor.eval.EvalMain against the local stack (docker compose up -d).
// Pass options with -PevalArgs="--generation --sample=10 --subset=20 --update-baseline".
tasks.register<JavaExec>("eval") {
    group = "verification"
    description = "Evaluates retrieval (and optionally generation) on the golden dataset"
    dependsOn(tasks.classes)
    classpath = sourceSets["main"].runtimeClasspath
    mainClass = "dev.codementor.eval.EvalMain"
    workingDir = rootProject.projectDir
    jvmArgs("-Xmx2g")
    javaLauncher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(21) }
    val evalArgs = (project.findProperty("evalArgs") as String?) ?: ""
    args(evalArgs.split(" ").filter { it.isNotBlank() })
}

tasks.test {
    useJUnitPlatform()
    maxHeapSize = "1g"
    testLogging {
        events("failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
    finalizedBy(tasks.jacocoTestReport)
}
