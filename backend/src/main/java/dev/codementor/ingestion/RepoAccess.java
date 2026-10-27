package dev.codementor.ingestion;

import dev.codementor.common.ApiException;
import dev.codementor.security.AuthUser;
import org.springframework.stereotype.Component;

// Authorisation rules for repositories (per-user isolation):
//   read  -> owner, any user for shared demo repos, or ADMIN
//   write -> owner or ADMIN
// Missing and forbidden repos both return 404 so ids cannot be probed.
@Component
public class RepoAccess {

    private final RepoRepository repos;

    // Uses the repo table for ownership checks.
    public RepoAccess(RepoRepository repos) {
        this.repos = repos;
    }

    // Returns the repo if the user may read it.
    public Repo requireReadable(AuthUser user, long repoId) {
        Repo repo = repos.findById(repoId).orElseThrow(() -> ApiException.notFound("Repository"));
        if (repo.ownerId() == user.id() || repo.shared() || user.isAdmin()) {
            return repo;
        }
        throw ApiException.notFound("Repository");
    }

    // Returns the repo if the user may modify it.
    public Repo requireWritable(AuthUser user, long repoId) {
        Repo repo = repos.findById(repoId).orElseThrow(() -> ApiException.notFound("Repository"));
        if (repo.ownerId() == user.id() || user.isAdmin()) {
            return repo;
        }
        throw ApiException.notFound("Repository");
    }

    // Like requireReadable but also requires a usable index.
    public Repo requireQueryable(AuthUser user, long repoId) {
        Repo repo = requireReadable(user, repoId);
        if (repo.chunkCount() == 0) {
            throw ApiException.conflict("Repository is not indexed yet (status " + repo.status() + ")");
        }
        return repo;
    }
}
