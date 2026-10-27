package dev.codementor.eval;

import dev.codementor.CodeMentorApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

// Command-line entry point of `./gradlew eval`: boots the application WITHOUT a web server in the "eval" profile,
// runs the EvalRunner and exits with its code (non-zero fails the Gradle task and therefore the CI job).
public final class EvalMain {

    private EvalMain() {
    }

    // Starts Spring, runs the evaluation, exits. LLM_PROFILE (ollama | groq | gemini) selects the provider order,
    // exactly like SPRING_PROFILES_ACTIVE does for the server; CI uses groq with a key from GitHub secrets.
    public static void main(String[] args) throws Exception {
        String llmProfile = System.getenv().getOrDefault("LLM_PROFILE", "ollama");
        int code;
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(CodeMentorApplication.class)
                .profiles("eval", llmProfile)
                .web(WebApplicationType.NONE)
                .run(args)) {
            code = ctx.getBean(EvalRunner.class).run(EvalRunner.Options.parse(args));
        }
        System.exit(code);
    }
}
