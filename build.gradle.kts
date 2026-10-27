// Root build: exposes the friendly `./gradlew eval` entry point required by the spec.
// It simply delegates to the backend's eval task (see backend/build.gradle.kts).
tasks.register("eval") {
    group = "verification"
    description = "Runs the retrieval/generation evaluation and writes docs/eval/report.md"
    dependsOn(":backend:eval")
}
