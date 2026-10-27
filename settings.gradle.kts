// Root settings: one Gradle build with the Spring Boot backend as a subproject.
// The foojay plugin lets CI download a JDK 21 toolchain automatically if missing.
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "codementor-ai"

include("backend")
