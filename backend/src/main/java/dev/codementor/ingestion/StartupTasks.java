package dev.codementor.ingestion;

import dev.codementor.config.AppProperties;
import dev.codementor.security.AppUser;
import dev.codementor.security.Role;
import dev.codementor.security.UserRepository;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

// Work done once the application is ready:
//   1. Crash recovery: jobs left QUEUED/RUNNING by a previous process are marked FAILED (they can never finish).
//   2. Demo mode: index a public sample repository owned by a system user and shared with everyone, so a fresh
//      deployment is useful immediately and visitors do not spend free quota indexing their own repos.
@Component
public class StartupTasks {

    private static final Logger log = LoggerFactory.getLogger(StartupTasks.class);
    static final String SYSTEM_EMAIL = "system@codementor.local";

    private final JobRepository jobs;
    private final RepoRepository repos;
    private final UserRepository users;
    private final IngestionService ingestion;
    private final PasswordEncoder encoder;
    private final AppProperties props;

    // Collaborators are injected.
    public StartupTasks(JobRepository jobs, RepoRepository repos, UserRepository users, IngestionService ingestion,
                        PasswordEncoder encoder, AppProperties props) {
        this.jobs = jobs;
        this.repos = repos;
        this.users = users;
        this.ingestion = ingestion;
        this.encoder = encoder;
        this.props = props;
    }

    // Runs after startup.
    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        int failed = jobs.failInterrupted();
        if (failed > 0) {
            log.warn("Marked {} interrupted ingestion job(s) as FAILED", failed);
        }
        if (props.demo().enabled()) {
            seedDemoRepo();
        }
    }

    // Indexes the demo repository if it is not READY yet (idempotent across restarts).
    void seedDemoRepo() {
        AppUser system = users.findByEmail(SYSTEM_EMAIL)
                .orElseGet(() -> users.create(SYSTEM_EMAIL, encoder.encode(UUID.randomUUID().toString()), Role.USER));
        IngestionService.GithubCoordinates c = IngestionService.parseGithubUrl(props.demo().repoUrl());
        var existing = repos.findByOwnerAndName(system.id(), c.owner() + "/" + c.name());
        if (existing.isPresent() && existing.get().status() == Repo.RepoStatus.READY) {
            return;
        }
        try {
            IngestionService.Accepted accepted = ingestion.addGithub(system.id(), props.demo().repoUrl(), props.demo().ref(), true);
            log.info("Demo repository {} queued for indexing (job {})", props.demo().repoUrl(), accepted.jobId());
        } catch (RuntimeException e) {
            log.warn("Could not seed demo repository: {}", e.getMessage());
        }
    }
}
