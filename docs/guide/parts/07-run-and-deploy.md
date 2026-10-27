## 7. Run locally and deploy for free

### 7.1 Run locally (Windows PowerShell)

```powershell
# 1. Infrastructure: Postgres 16 + pgvector (host port 5433) and Redis (6380)
cd "D:\Crack - Google or  Die\Projects\CodeMenterAI"
docker compose up -d

# 2. An LLM. Either local Ollama (no key needed) ...
ollama pull qwen3:4b-instruct
# ... and/or free cloud keys (never commit them):
$env:GEMINI_API_KEY = "<key from https://aistudio.google.com/apikey>"
$env:GROQ_API_KEY   = "<key from https://console.groq.com/keys>"

# 3. Backend (Java 21). First start downloads the ONNX embedding model (~90 MB) once.
$env:JAVA_HOME = "C:\Program Files\Java\jdk-21.0.12"
$env:JWT_SECRET = "local-dev-secret-change-me-0123456789abcdef"
$env:ADMIN_EMAILS = "you@example.com"
.\gradlew.bat :backend:bootRun --args="--spring.profiles.active=ollama"   # or gemini / groq
# API on http://localhost:8088 ; health: http://localhost:8088/actuator/health

# 4. Frontend
cd frontend; npm ci; npm run dev     # http://localhost:5173
```
Bash/macOS/Linux: use `./gradlew`, `export VAR=value`, and the same commands otherwise.

**Use it.** Register (an email listed in `ADMIN_EMAILS` becomes ADMIN), add
`https://github.com/spring-projects/spring-petclinic`, watch the progress bar (about 20 s), then ask
"How are owners searched by last name?" and click a citation.

**API with curl** (Git Bash):
```bash
TOKEN=$(curl -s -X POST localhost:8088/api/auth/login -H 'Content-Type: application/json' \
  -d '{"email":"you@example.com","password":"your-password"}' | python -c "import sys,json;print(json.load(sys.stdin)['token'])")
curl -s -X POST localhost:8088/api/repos/github -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"url":"https://github.com/spring-projects/spring-petclinic"}'
curl -s -X POST localhost:8088/api/chat -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"repoId":1,"question":"Which validation rules apply when a new pet is added?"}'
curl -N -X POST localhost:8088/api/chat/stream -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"repoId":1,"question":"What database is used by default?"}'
curl -s -X POST localhost:8088/api/agent/run -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
  -d '{"repoId":1,"question":"How is a new visit created and validated?"}'
```

**Tests and evaluation.**
```powershell
.\gradlew.bat :backend:check                         # 86 tests (unit + Testcontainers/WireMock) + coverage gate
cd frontend; npm test; npm run build; cd ..
.\gradlew.bat eval -PevalArgs="--generation --sample=10"
```

**Observability.**
```powershell
$env:PUBLIC_METRICS="true"   # before starting the backend, so Prometheus can scrape it
docker compose --profile observability up -d    # Grafana http://localhost:3001 -> dashboard "CodeMentor AI"
```

### 7.2 Connect an MCP client
1. Get an MCP token: `POST /api/auth/mcp-token` with your API token (30-day token, scope `mcp`).
2. **Claude Code:** `claude mcp add --transport http codementor http://localhost:8088/mcp --header "Authorization: Bearer <mcp-token>"`
   then ask Claude: "Use codementor to find where owners are searched in spring-projects/spring-petclinic."
3. **Gemini CLI** (`~/.gemini/settings.json`): `{"mcpServers":{"codementor":{"httpUrl":"http://localhost:8088/mcp","headers":{"Authorization":"Bearer <mcp-token>"}}}}`
4. **Claude Desktop** (stdio only): bridge with `npx -y mcp-remote http://localhost:8088/mcp --header "Authorization: Bearer <mcp-token>"`
   as the server command in `claude_desktop_config.json`.

### 7.3 Deploy for $0
Full instructions: `deploy/README.md`. Summary of Path A:

1. **Neon** (or Supabase): create a project, run `CREATE EXTENSION vector; CREATE EXTENSION pg_trgm;`, build
   `DATABASE_URL=jdbc:postgresql://<host>/<db>?sslmode=require`.
2. **Upstash** Redis: copy `REDIS_URL=rediss://default:<password>@<host>:6379`.
3. **Render** free web service from `render.yaml` (Docker, `backend/Dockerfile`), with secrets: database, Redis,
   `GEMINI_API_KEY`/`GROQ_API_KEY`, `ADMIN_EMAILS`, `CORS_ALLOWED_ORIGINS`. Note the free plan sleeps after 15
   minutes (cold start about a minute); demo mode pre-indexes spring-petclinic.
4. **Cloudflare Pages**: root `frontend`, build `npm ci && npm run build`, output `dist`, `VITE_API_URL` = backend URL.
5. **GitHub Actions**: `ci.yml` (tests, image to GHCR), `eval.yml` (quality gate), `deploy.yml` (Render hook +
   Pages). Secrets: `GROQ_API_KEY`, `RENDER_DEPLOY_HOOK_URL`, `CLOUDFLARE_API_TOKEN`, `CLOUDFLARE_ACCOUNT_ID`.
6. **Protect quotas:** rate limit + daily cap, semantic cache, demo repository, provider fallback.

Path B (Oracle Always Free VM, Docker Compose + Caddy auto-HTTPS + DuckDNS) is in `deploy/oracle/`.

### 7.4 Production-readiness checklist (what to do before real users)

| Area | Done in this build | Before real production |
|---|---|---|
| Secrets | env vars only; prod refuses to start without `JWT_SECRET`; secrets masked in logs | Use a secret manager; rotate `JWT_SECRET` (supports re-login) |
| Auth | JWT HS256 pinned, scopes, roles, BCrypt | Refresh tokens, email verification, httpOnly-cookie BFF, account lockout |
| Abuse | token bucket + daily cap + injection heuristics | WAF/CDN rate limits, CAPTCHA on register, per-IP limits on uploads |
| Data | Flyway migrations, cascades, idempotent ingestion | Automated backups (Neon PITR), retention policy for conversations/traces |
| Reliability | provider fallback, cooldown, fail-open cache/limiter, crash recovery for jobs | Durable queue for ingestion (e.g. a DB-polling worker or Pub/Sub) so jobs survive restarts |
| Observability | Prometheus metrics, Grafana dashboard, OTel tracing bridge | Alerts on 5xx rate, p95 latency, fallback spikes, cost per day |
| Quality | golden set + CI gate | Larger/curated golden sets per domain, human review of judge scores, online feedback |
| Scale | single instance | See section 8.5 (sharding, async workers, caching tiers) |
