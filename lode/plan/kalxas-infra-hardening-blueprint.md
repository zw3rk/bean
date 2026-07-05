---
type: Plan
title: "Kalxas infra hardening blueprint — perimeter, cost, integrity, resilience (no new Hetzner boxes)"
status: partially-implemented
created: 2026-07-04
---

# Kalxas infra hardening blueprint

The execution blueprint for hardening the Kalxas intelligence platform. It converts the findings of the
[state-of-the-union report](../reports/2026-07-03-kalxas-platform-state-of-the-union.md), the
[DDoS/cost/latency PRD](kalxas-ddos-cost-latency-protection-prd.md) (R1–R10 + kill switches + §18), and
the adversarial + prior security audits into a **dependency-ordered, quality-gated work plan** a team
(human operator + subagents) can execute.

> **Hard constraint (this iteration): NO NEW HETZNER MACHINES.** Anything that requires a second/standby
> box — ClickHouse replication (Option B), a warm re-deriving standby (Option C), moving Box A's
> ClickHouse off-box, or a dedicated monitoring host — is **deferred** to
> [kalxas-ha-standby-r2-restore-drill.md](kalxas-ha-standby-r2-restore-drill.md) and §13 below. Every
> task here runs on the **existing** two boxes + Cloudflare + fly, or is a repo/edge-config change.

## How to use this document

- Each task has a stable **ID** (e.g. `A2`), a **Surface** (where the change lands), an **Owner class**
  (who can do it), a **Depends** list (blocking task IDs), a **critical review** (why it's right + what
  can go wrong), and a **Quality gate** (the mechanical check that closes it).
- §11 is the original flat **task table** with current status. Do not seed a fresh todo list from the old
  dependency plan without reading the status column.
- §10 is the **dependency DAG + wave plan** — a subagent picks any task whose `Depends` are all done.
- §12 proposes `make verify-infra` — a probe harness that encodes the acceptance gates as CI-able checks.
- Security fixes follow the repo's **rule 9**: write the failing regression test *first* (red), then fix
  (green). Gates below name the test to add.

## Current status refresh (2026-07-05)

This blueprint is no longer a pure proposal. Source/test-backed repo tasks landed for D1/D2/D4,
E1-E5, F1-F3, B3, G1/G2, I1, K1/K2/K3, and the local/query-cost pieces C2/C3/H4. Infra work recorded
as live in the completion handoff covers A1/A2/A3/C1/H3 plus the incident fixes.

Still open:
- **D3 is partial:** the enricher verifies before emitting rows, but `hash_verified` is not propagated
  into `block_contents`/`tx_identity`, and public raw-body decode does not independently reject a
  mismatched block hash.
- **Operator-gated perimeter/DR/secrets:** A4/B1/B2/B4/H1/H2/I2/I3/J2/J3, plus any R2 restore drill.
- **I4 is decided, not pending:** keep `bean-sentry-preview` unless product requirements justify a
  disruptive new-app/IP/DNS migration.

## Guiding principles (and why)

1. **Config before code.** The five highest-leverage fixes are edge/OS config, not app rewrites — they
   close the biggest exposure fastest with the least regression risk. Do Wave 0 first.
2. **Surgical over blanket.** The PRD's "firewall origins to Cloudflare" is too coarse for a box whose
   ingest path is dialed by non-Cloudflare fly IPs. We target the *specific* path/port that needs it
   (see A1 vs A4) rather than breaking working paths.
3. **Verify, then tighten.** Every limit/quota (ClickHouse `max_*`, rate limits, cache rules) is measured
   against real traffic/queries *before* enforcement, so we don't 5xx the observatory. Gates encode this.
4. **Deploy-free degradation.** Kill switches read a KV/flag the operator flips without a code deploy
   (PRD §18) — click-ops and redeploys are too slow in an incident.
5. **Defense in depth on integrity.** Content-address verification is layered (bounds now → verify-on-read
   at the enricher → coordinator hash later) because a full hash-check in the coordinator needs CBOR
   decode of Cardano's *sub-structure* hashing (see D2's critical review).

## Change surfaces & owner classes

| Surface | What lives there | Who executes | Deploy path |
|---|---|---|---|
| **repo** (`cardano-bean`) | Workers (`cloud/*`), fly `entrypoint.sh`, `config/sentry-clickhouse/*`, `scripts/*`, tests | **subagent** (PR) | `wrangler deploy` / `make sentry-fly-deploy` / merge |
| **infra** (`~/Projects/zw3rk/infra/ops`) | NixOS hosts, Caddy, ClickHouse users/profile, firewall, systemd, agenix | **subagent drafts PR; operator applies** | `colmena apply --on {intelligence,idx}` |
| **cf-edge** (Cloudflare account) | WAF, rate-limit rulesets, cache rules, Authenticated Origin Pulls, DNS proxy toggles, Logpush | **operator** (or subagent via CF API token, if granted) | CF API / Terraform / dashboard |
| **owner** | secrets (`wrangler secret put`, `fly secrets`, agenix), DNS records, fly app rename/IPs | **operator only** | manual |

> **Coordination note.** The infra repo was last seen on a teammate's dirty WIP branch. **Gate every
> `colmena apply` on a clean, reviewed infra branch** (a phase-exit check), or you risk deploying
> unrelated unfinished work.

---

## Workstream A — Perimeter / origin lockdown (PRD R1)

**Goal:** stop attackers bypassing edge controls by hitting the Hetzner IPs directly, and stop leaking
admin surfaces. Grounded in `basics.nix:65-70` (80/443/22/5201 open to `0.0.0.0/0`), `monitoring.nix:10`
(node-exporter `:9100` public on both boxes), and the confirmed **ACME HTTP-01** mode
(`sentry-ingest.nix:495`, `bean-index.nix:418`) that pins the current hostnames to direct DNS.

### A1 — Allowlist Cloudflare egress on Caddy `/clickhouse` (intel.kalxas.com)
- **Surface:** infra · **Owner:** subagent→operator · **Depends:** — · **Severity:** High (M-1/R9)
- **Why:** the `/clickhouse/*` Caddy passthrough (`sentry-ingest.nix:502-504`) is a public arbitrary-read-SQL
  surface gated only by the `sentry_ro` password; the *only* legitimate caller is the CF Worker, whose
  fetches egress from Cloudflare IP ranges. `clickhouse.ts:26-42/55-69` shows the Worker is the sole user
  (read `sentry_ro`, write `sentry_anchor`). bean-index anchor writes use the **VLAN** (`10.0.40.1`), not
  this path, so they're unaffected.
- **Change:** add a Caddy `@cf remote_ip <cloudflare-ranges>` matcher on the `/clickhouse/*` handler;
  non-CF source → `respond 403`. Source the ranges from a small timer that refreshes
  `https://www.cloudflare.com/ips-v4` + `-v6` into a file Caddy imports (don't hardcode).
- **Critical review:** this is surgical — it does **not** touch the `/` ingest path (dialed by fly IPs),
  so no cert/DNS change and no sentry breakage. Risk: CF ranges change; the refresh timer mitigates. Does
  **not** by itself fix credential-stuffing if CF ranges are spoofable — but CF-origin traffic can't be
  source-spoofed over TCP, so combined with the `sentry_anchor` password this is strong. Pairs with C-workstream
  ClickHouse limits (C1) and A6 (verify `default` user disabled).
- **Gate:** from a non-CF host, `curl https://intel.kalxas.com/clickhouse/?query=SELECT+1` → 403; the
  Worker's `/v1/networks` still 200s (proves CF egress still allowed). Add the probe to `make verify-infra`.

### A2 — Bind node-exporter to the VLAN (both boxes)
- **Surface:** infra · **Owner:** subagent→operator · **Depends:** — · **Severity:** Medium (R1/admin_internal)
- **Why:** `monitoring.nix:10` `openFirewall = true` exposes `:9100` to the internet on both boxes — host
  metrics (RAM, disk, net, process list hints) world-readable.
- **Change:** set node-exporter `listenAddress = "10.0.40.x"`, `openFirewall = false`; open `:9100` only on
  the `vlan4000` firewall interface (mirrors the ClickHouse `:8123` VLAN-only pattern at
  `x86_64-intelligence.nix:70`).
- **Critical review:** prerequisite for H3 (Prometheus on Box B scrapes both exporters over the VLAN). No
  downside; the only current scraper is (should be) internal.
- **Gate:** `curl http://<public-ip>:9100/metrics` → connection refused/timeout; `curl http://10.0.40.x:9100/metrics`
  from the peer box → 200.

### A3 — Tighten `basics.nix` public port set + document intent
- **Surface:** infra · **Owner:** subagent→operator · **Depends:** — · **Severity:** Medium
- **Why:** `basics.nix:66-70` opens `5201` (iperf) alongside 22/80/443 to the world. iperf3 as a public
  listener is a bandwidth-abuse/DoS lever.
- **Change:** remove `5201` from the public set (move to VLAN or on-demand); restrict `22` to admin/VPN
  IPs if a jump path exists (else leave + rely on key-only + fail2ban — note in the doc).
- **Critical review:** low-risk; confirm no ops tooling relies on public iperf before removal. SSH tightening
  is owner-judgement (don't lock yourself out) — leave as a documented recommendation, not a hard change.
- **Gate:** `nmap`/`nc -vz <ip> 5201` → closed; SSH still reachable for the operator.

### A4 — Put Box B public APIs behind Cloudflare (orange-cloud) — cert prerequisite
- **Surface:** infra + cf-edge + owner · **Owner:** subagent drafts, operator applies · **Depends:** — · **Severity:** High
- **Why:** `*.idx.kalxas.com` and `*.kalxas.rest` (Kupo/Ogmios/UtxoRPC/Cardanoscan, `bean-index.nix:266-303`)
  are **public product surfaces** served **direct** from Box B with no rate-limit/body-cap/timeout. They
  can't simply be firewalled off (they're meant to be public), but fronting them with Cloudflare gets
  edge rate-limiting + caching + WAF "for free" and then lets us firewall the origin to CF.
- **Change (ordered sub-steps — this is the cert dependency the SOTU flagged):**
  1. `A4a` provision a Cloudflare API token scoped to DNS edit for `kalxas.com` (owner).
  2. `A4b` switch Box B Caddy from ACME **HTTP-01 → DNS-01** (Cloudflare plugin) *or* install a Cloudflare
     **Origin CA** cert — so issuance no longer needs inbound `:80` from Let's Encrypt (infra).
  3. `A4c` set the `*.idx` / `*.kalxas.rest` DNS records to **proxied** (orange cloud) (owner).
  4. `A4d` firewall Box B `:80/:443` to Cloudflare ranges (+ admin) (infra); enable Authenticated Origin Pulls.
- **Critical review:** DNS-01 vs Origin CA is a genuine fork — DNS-01 keeps auto-renewal but needs the API
  token in Caddy; Origin CA is a 15-year cert (no renewal plumbing) but must be installed/rotated manually.
  **Recommend DNS-01** (renewal automation > manual rotation). Ordering is strict: **A4d must not precede
  A4c**, or you firewall out Let's Encrypt/clients before CF fronts the host (outage). Ogmios is a
  **WebSocket** surface — verify CF proxies WS on these routes (it does) and that the Caddy `h2c`/WS upgrade
  still works behind the proxy (`bean-index.nix:258`). This unblocks B2 (edge rate-limit on Box B routes).
- **Gate:** `dig`/CF shows proxied; origin `:443` refuses non-CF source (A4d); `wss://mainnet.idx.kalxas.com/ogmios`
  handshakes through CF; a Cardanoscan `/api/v1` GET returns unchanged JSON (parity vs pre-change capture).

### A5 — Box A ingest: keep bearer, evaluate Cloudflare Tunnel (analysis task)
- **Surface:** repo/infra (analysis) · **Owner:** subagent · **Depends:** — · **Severity:** Low (analysis)
- **Why:** the `/` ingest path (`intel.kalxas.com`, `sentry-ingest.nix:496-510`) is dialed by fly sentries
  (non-CF IPs), so it can't be CF-locked without routing ingest through CF. It's already bearer-gated and
  refuses unauth non-loopback start (`IngestServer.java:69-76`).
- **Change:** produce a short decision note: (a) status quo (bearer + open) vs (b) route ingest via a
  Cloudflare Tunnel / thin ingest Worker so it too can be CF-locked. No implementation this iteration.
- **Critical review:** (b) adds a hop + a failure mode to the crown-jewel event path; the bearer + durable
  spool already give strong control. Likely conclusion: defer (b); document. Recorded so it isn't lost.
- **Gate:** decision note committed under `lode/`; no infra change.

### A6 — Confirm ClickHouse `default` user disabled/passworded; scope `sentry_anchor`
- **Surface:** infra · **Owner:** subagent→operator · **Depends:** — · **Severity:** Medium (M-1)
- **Why:** the M-1 exposure assumes CH auth is the last line; verify `default` isn't an open door and the
  writer is least-privilege.
- **Change:** in the CH users config, ensure `default` is disabled or strong-passworded and bound loopback;
  scope `sentry_anchor` grants to INSERT on exactly its tables (`metadata_anchor`, `pool_dim`,
  `script_registry`), not `*`.
- **Critical review:** grounded in `clickhouse-ro.nix` (only `sentry_readonly` profile is shown; `default`
  and `sentry_anchor` definitions must be located and audited — they may live in the base CH module). Verify
  before asserting; this is partly an audit task.
- **Gate:** `SHOW GRANTS FOR sentry_anchor` = INSERT on the 3 tables only; `default` login from a non-loopback
  host fails.

---

## Workstream B — Cloudflare edge protection (PRD R5, R6)

**Goal:** reject/absorb abuse at the edge before it reaches Workers/ClickHouse/Box B. Nothing here is in
`wrangler.toml` today (rate-limit/WAF/cache rules are account-level). Codify via the **Cloudflare API /
Terraform**, with a documented dashboard runbook as fallback.

### B1 — Rate-limit rules on the Worker analytics + `/mcp`
- **Surface:** cf-edge · **Owner:** operator (or subagent w/ CF token) · **Depends:** — · **Severity:** High (R6/R7)
- **Why:** `/v1/*` + `/mcp` are unauthenticated `expensive_analytics` with **no rate limit** (`rest.ts`,
  `mcp.ts`); the only backstop is a 5 s edge cache + per-query timeout. The `/mcp` rate-limit is a known
  un-deployed follow-up ([2026-07-01-kalxas-mcp-endpoint.md](../reports/2026-07-01-kalxas-mcp-endpoint.md)).
- **Change:** CF rate-limiting rules (per-IP + managed challenge) on `/mcp`, `/v1/dex/*`, `/v1/cnt/*`,
  `/v1/chain`, `/v1/blocks/*`, `/v1/tx/*`, `/v1/stream`. Start in **log/count** mode, measure, then enforce.
- **Critical review:** thresholds must clear the observatory's own burst (it fetches ~10 panels on load +
  a stream). Measure real per-visitor rate first (verify-then-tighten). `/v1/stream` needs a *connection*
  rate limit, not request rate. Codify as Terraform so it's reviewable/reproducible (avoid click-ops drift).
- **Gate:** a scripted burst (e.g. `hey`/`k6`) to `/v1/dex/pools` exceeds the limit → `429`; a normal
  observatory load does not. Rules committed as Terraform/JSON in the repo.

### B2 — Rate-limit + WAF on Box B public APIs
- **Surface:** cf-edge · **Owner:** operator · **Depends:** A4 · **Severity:** High
- **Why:** the Kupo/Ogmios/Cardanoscan surfaces are the single largest under-scored public surface; once
  behind CF (A4) they can be rate-limited/cached at the edge instead of adding Java bulkheads.
- **Change:** per-IP rate limits on `*.kalxas.rest`/`*.idx` heavy routes; WAF managed rules; cache GETs
  (see B4). Also enforce a max response body via CF (defense with E-workstream Caddy caps).
- **Critical review:** blocked by A4 (rules only apply to proxied hostnames). Ogmios WS can't be
  request-rate-limited the same way — use connection limits. Verify Cardanoscan clients (if any external
  consumers exist) aren't broken by the limit — coordinate before enforce.
- **Gate:** burst to `/api/v1/...` → 429; WS still connects; `make verify-infra` probe added.

### B3 — Cache-key-on-path + reject unknown params (immutable routes)
- **Surface:** cf-edge + repo · **Owner:** operator + subagent · **Depends:** — · **Severity:** High (R5)
- **Why:** unknown query params are **ignored, not rejected** (validation is injection-only), and CF's
  default cache key includes the query string → `?x=random` busts cache on `immutable` routes, forcing
  Worker + R2/ClickHouse every hit (cheapest denial-of-wallet vector).
- **Change (two layers):** (1) CF Cache Rule: cache-key = **path only** on `/v1/bodies/*`,
  `/v1/block-contents`, `/v1/tx-detail`; WAF rule to `400` unknown params there. (2) In the Worker, build
  the internal `caches.default` key from `pathname + allowlisted params` and 400 on unknown params
  (belt-and-suspenders; `worker.ts:113-120` currently keys on the full URL).
- **Critical review:** the Worker-side normalization protects even if a CF rule is misconfigured, and is a
  cheap, testable code change. Ensure the allowlist matches each route's real params (`network`,`hash`,`tx`).
- **Gate:** unit test: two requests differing only by `?x=` hit the same cache key / the 2nd is served from
  cache; unknown param → 400. `curl` probe in `make verify-infra`.

### B4 — Cache Box B read APIs at the edge
- **Surface:** cf-edge · **Owner:** operator · **Depends:** A4 · **Severity:** Medium (cost)
- **Why:** many Kupo/Cardanoscan reads are effectively immutable-by-slot; edge-caching them cuts origin
  load massively.
- **Change:** CF cache rules for the deterministic GET routes (e.g. by-hash/by-slot), short TTL for
  tip-relative ones; ensure the origin sets sane `cache-control` (Caddy or bean-index response headers).
- **Critical review:** must not cache tip-relative/`/health` responses; needs per-route classification
  (ties to R2 route inventory). Blocked by A4.
- **Gate:** repeat GET of a by-hash route shows `cf-cache-status: HIT`; a tip route shows `DYNAMIC`.

---

## Workstream C — ClickHouse query guards (PRD R9)

### C1 — Add the four missing `max_*` limits + a real quota to `sentry_readonly`
- **Surface:** infra · **Owner:** subagent→operator · **Depends:** C2 (verify) · **Severity:** High (R9)
- **Why:** `clickhouse-ro.nix` has only `readonly=1`, `max_result_rows=1000000`, `max_execution_time=30`,
  and an empty `<default/>` quota — a single `sentry_ro` query can scan unbounded rows/bytes and use up to
  `0.6×RAM` (`x86_64-intelligence.nix:52`) for 30 s, starving the co-located `-Xmx8g` validator.
- **Change:** add to the `sentry_readonly` profile: `max_rows_to_read`, `max_bytes_to_read`,
  `max_memory_usage`, `max_result_bytes`; lower `max_result_rows`; define a non-empty per-user `quota`
  (queries/errors/result-rows per interval). Server-set profile limits **do** apply to `readonly=1` users
  (the client just can't override them — which is exactly what we want).
- **Critical review:** **must be sized against real query costs first (C2), or the observatory 5xxs.** Some
  panels have no time window and legitimately scan a lot — see C3. Order: C2 → C3 → C1. `readonly=1`
  (not 2) is correct: forbid client setting changes; pin limits server-side.
- **Gate:** replay every panel + `/mcp` query under the new profile against prod-sized data → none exceed;
  a deliberately-broad query (`SELECT * FROM sentry.events`) → rejected with a `max_rows_to_read` error.

### C2 — Measure panel/route query cost (baseline)
- **Surface:** repo · **Owner:** subagent · **Depends:** — · **Severity:** High (enabler)
- **Why:** we cannot set safe limits without knowing real `read_rows/read_bytes/memory` per template.
- **Change:** a script that runs each SQL builder (`panels.ts`, `chain-sql.ts`) against ClickHouse
  `system.query_log`, emitting a cost table per route; commit under `lode/reports/`.
- **Critical review:** run read-only against prod (or a copy) at representative data volume. This is the
  "estimate query cost before enforcing" the PRD §R9 asks for, done offline once.
- **Gate:** a committed cost report with `read_rows/bytes/memory` per route.

### C3 — Add time windows to unbounded panels
- **Surface:** repo · **Owner:** subagent · **Depends:** C2 · **Severity:** Medium
- **Why:** `networksSql`, `validationSql`, `poolsSql` (`panels.ts`) scan all history — the panels C1's
  limits would break, and inherently expensive.
- **Change:** add sensible time/`LIMIT` windows (mirroring the 60/30/20-min windows other panels use);
  keep a documented "full history" variant only behind an auth tier if needed.
- **Critical review:** confirm the observatory doesn't semantically need all-history for these (it renders
  recent state) — verify against the SPA before narrowing. Regression: snapshot the panel output shape.
- **Gate:** panel output shape unchanged for the default window; query cost (C2 re-run) drops below C1 limits.

---

## Workstream D — Coordinator integrity & bounds (C-1, C-2, H-2)

### D1 — Fail closed when `AUTH_TOKEN` is unset
- **Surface:** repo · **Owner:** subagent · **Depends:** — · **Severity:** Critical (C-1)
- **Why:** every gate is `if (env.AUTH_TOKEN)` and `sign()` returns `"dev"` when unset
  (`coordinator-cf/src/worker.ts:52-58,66-70,129-133,205-206`) — a missing secret turns
  `coordinator.kalxas.com` into an open claim/PUT/bloom endpoint.
- **Change:** reject claim/put/bloom with `503` when `AUTH_TOKEN` is unset; gate any dev path behind an
  explicit `env.ALLOW_INSECURE_DEV === "1"`; never let `sign()` emit a constant in production.
- **Critical review:** trivially correct and high value. Add a **deploy preflight** (D4) so a real
  misconfig is caught. Rule 9: write the failing test first.
- **Gate:** `test/`: handler returns 503 for claim/put/bloom when `AUTH_TOKEN` undefined and
  `ALLOW_INSECURE_DEV` unset; passes when set. Red-first.

### D2 — Bound claim/put size & item count
- **Surface:** repo · **Owner:** subagent · **Depends:** — · **Severity:** High (H-2)
- **Why:** `claim` reads the whole body with no `Content-Length` cap and loops an attacker-declared count;
  `putBody` streams `req.body` to R2 with no size cap (`worker.ts:104,135`, `claim.ts:36-40`).
- **Change:** hard byte cap before `arrayBuffer()` (claim ≤ few KB; put ≤ max block size, e.g. 128 KB);
  cap `items.length ≤ 256`; return `413`/`400` past the cap.
- **Critical review:** pick the PUT cap from the real max block size (mainnet block ≈ 88 KB; leave headroom).
  This is the pragmatic first half of C-2's mitigation (limits blast radius even before hash verification).
- **Gate:** `test/`: a 1 MB PUT → 413; a 10 000-item claim → 400; a normal batch → 200.

### D3 — Content-address verification (phased; verify-on-read at the enricher)
- **Surface:** repo · **Owner:** subagent · **Depends:** D2 · **Severity:** Critical (C-2)
- **Current status (2026-07-05):** **PARTIAL.** Enricher-side verification landed; `hash_verified`
  propagation and public API refusal/labeling are still open.
- **Why:** the PUT capability HMACs only `key\nexp`, never the body, and nothing checks the body hashes to
  its content-address key (`worker.ts:135`) → a capability holder stores arbitrary CBOR under a legit
  hash, served `immutable` for a year and trusted by the API/observatory (root of the H-3 XSS chain).
- **Critical review — why phased:** a *correct* check is **not** `blake2b256(body) == idHex`. A Cardano
  **txid** is `blake2b256(tx_body)` (a sub-structure), and a **block hash** is `blake2b256(header)` — not a
  hash of the whole uploaded object. Verifying in the coordinator Worker therefore needs a CBOR decoder to
  extract the tx body / header (the logic already exists in `sentry-api-cf/src/block-contents.ts` and in
  `sentry-enricher`, not in the coordinator). So:
  - **D3a (landed):** the **enricher** (`sentry-enricher`, which already decodes) verifies the hash on read
    and refuses to emit mismatched enriched rows.
  - **D3b (open):** propagate `hash_verified` / mismatch state into ClickHouse rows or equivalent metadata,
    and make the public API/observatory refuse-or-label mismatches.
  - **D3c (follow-up):** port the minimal txid/header-hash into the coordinator (or a verify-on-write step)
    to reject at ingest. Larger; can wait behind D3a.
- **Change:** D3a is implemented; complete D3b/D3c before closing the blueprint acceptance criterion.
- **Gate:** `test/` (enricher): a body that doesn't hash to its key → marked MISMATCH + not served as
  verified; a valid body → OK. Regression `Regression_<issue>_coordinator_content_address`.

### D4 — Deploy preflight for the coordinator (and the API worker)
- **Surface:** repo · **Owner:** subagent · **Depends:** D1 · **Severity:** Medium
- **Why:** the fail-open class (C-1) and the `version_source=default` drift only bite because deploys have
  no assertion step.
- **Change:** a `scripts/` post-deploy smoke that asserts: a prod claim/put without a valid bearer/cap →
  401/403/503; `/v1/status` reports the intended `git_sha`; `/clickhouse` from non-CF → 403 (A1). Wire into
  the deploy make targets.
- **Critical review:** cheap insurance; make it fail the deploy, not just warn.
- **Gate:** the smoke script exits non-zero on a deliberately mis-set token in a staging deploy.

---

## Workstream E — Worker / API hardening (H-1, M-2, M-4, M-5, M-6)

### E1 — `/v1/stream` admission control
- **Surface:** repo · **Owner:** subagent · **Depends:** — · **Severity:** High (H-1)
- **Why:** unauthenticated SSE/WS with no per-IP/per-DO client cap; while any client is present the DO
  alarm polls ClickHouse (10 parallel queries / 15 s) — `chain-hub-do.ts:293,331-372,592`.
- **Change:** per-DO max active clients (reject beyond N with 429/`close`); cache the `panels` bundle in DO
  storage/KV so fanout doesn't re-query per client; degrade poll cadence under low/zero clients. Pair with
  a CF per-IP connection limit (B1).
- **Critical review:** the DO already drops on write failure; the gap is *admission* + *poll cost*. Ensure
  the cap is per-DO (per network) and generous enough for real usage (measure).
- **Gate:** `test/`: N+1 concurrent connects → the last is rejected; with 0 clients the alarm does not
  fire a ClickHouse poll.

### E2 — Self-guard `pair` inside `dexOhlcSql`/`dexOrderbookFillsSql`
- **Surface:** repo · **Owner:** subagent · **Depends:** — · **Severity:** Medium (M-6, latent injection)
- **Why:** both interpolate `pair` with no in-builder validation (`panels.ts:272,296`); safe only because
  callers validate first — fragile.
- **Change:** call `validateDexPair(pair)` inside both builders (parity with every other builder).
- **Gate:** `test/`: a builder called with a non-matching `pair` throws before emitting SQL.

### E3 — Sanitize public error responses
- **Surface:** repo · **Owner:** subagent · **Depends:** — · **Severity:** Medium (M-4)
- **Why:** `rest.ts:333` returns `String(e.message)` and `clickhouse.ts:38` embeds truncated CH error text;
  coordinator `worker.ts:75` returns raw exception text — leaks schema/query internals.
- **Change:** return a generic error + a request id; log details privately (CF logs).
- **Gate:** `test/`: a forced backend error → response body contains no `sentry.`/SQL fragments, includes a
  request id.

### E4 — Timeouts on coordinator fetches + cron
- **Surface:** repo · **Owner:** subagent · **Depends:** — · **Severity:** Medium (M-5)
- **Why:** `rest.ts:249,284` and `worker.ts:201` `fetch()` the coordinator with no timeout — a stalled
  coordinator hangs interactive requests and the scheduled handler.
- **Change:** shared `fetchWithTimeout` (`AbortSignal.timeout`) returning explicit 502/504.
- **Gate:** `test/`: a stalled upstream → the call rejects within the timeout, not indefinitely.

### E5 — Scope write-route CORS
- **Surface:** repo · **Owner:** subagent · **Depends:** — · **Severity:** Medium (M-2)
- **Why:** wildcard `Access-Control-Allow-Origin: *` + `Allow-Headers: authorization` on a worker that also
  has (bearer-gated) write routes (`rest.ts:61-65`); keep `*` on public GETs, scope writes.
- **Change:** the `/v1/stream/ingest` + `/pending-order` responses set CORS to the Kalxas origins only
  (mirror the stricter MCP origin gate).
- **Gate:** `test/`: preflight from a random origin to a write route → not `*`; to a GET → `*`.

---

## Workstream F — Observatory UI: XSS + CSP (H-3)

### F1 — Escape every dynamic field in `index.html`/`renderTxDetail`
- **Surface:** repo · **Owner:** subagent · **Depends:** — · **Severity:** High (H-3)
- **Why:** unescaped attacker-influenceable strings reach `innerHTML`: mint asset `t.name`
  (`public/index.html:482-483`), `pinfo.pool_name` (`:403`), validator `reject_reason` (`:289`), `sensor_id`
  (`:305`). A token minted `<img src=x onerror=…>` executes when its tx is opened — **stored XSS with no
  poisoning required**, plus a persistent variant via D3's poisoned body.
- **Change:** route every dynamic field through `esc()`/`textContent`; **escape quotes** in `escapeHtml`
  (`panel-format.js:306` currently only `[&<>]`) for attribute contexts.
- **Critical review:** this is the concrete residual of KSW-01 (partially fixed). Do it independently of the
  CSP (F3) — escaping is the real fix; CSP is depth. Regression test is mandatory (rule 9).
- **Gate:** `test/` (jsdom or a small harness): rendering an asset named `<img onerror=alert(1)>`, a
  `pool_name`, and a `reject_reason` with markup produces escaped text, no node with an `onerror`. Add
  representative malicious strings per the prior audit's KSW-01 remediation.

### F2 — Extract inline scripts to assets (CSP prerequisite)
- **Surface:** repo · **Owner:** subagent · **Depends:** — · **Severity:** Medium
- **Why:** `index.html` has two large inline `<script type="module">` blocks, so a strict
  `script-src 'self'` CSP is impossible until they're external.
- **Change:** move the inline modules to `public/*.js` assets (join the already-external `chain-stream.js`
  etc.); no behavior change.
- **Critical review:** pure refactor; keep it mechanical + verify the SPA still loads/streams. Blocks F3.
- **Gate:** the page has **no** inline `<script>`; the observatory renders + streams unchanged (manual/CI
  smoke).

### F3 — Add a strict CSP
- **Surface:** repo (`public/_headers` or Worker response) · **Owner:** subagent · **Depends:** F2 · **Severity:** Medium
- **Why:** no CSP today; CSP blunts any residual injection.
- **Change:** `default-src 'self'; script-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'`.
  Deliver via a `public/_headers` file (Workers Static Assets) **or** by setting the header on the HTML
  response — verify which mechanism the `[assets]` pipeline honors (assets are served before the fetch
  handler, so `_headers` is likely required).
- **Critical review:** confirm the delivery mechanism empirically (a wrong assumption ships no CSP silently);
  test that the SPA still works under the policy (no inline handlers, no eval).
- **Gate:** response carries the CSP header; the observatory functions; a CSP-violating inline script is
  blocked (browser console / a header-assert probe).

---

## Workstream G — Kill switches (PRD §5.5) — deploy-free

### G1 — KV-backed degrade flags read by the Worker
- **Surface:** repo + owner · **Owner:** subagent (code) + operator (flip) · **Depends:** — · **Severity:** Medium
- **Why:** **0 of 6** kill switches exist; an operator cannot degrade without a deploy (PRD §18).
- **Change:** the Worker reads a small KV doc (short-cached) exposing `cache_only_mode`,
  `analytics_readonly_degraded`, `live_feed_degraded`, `clickhouse_protection`. On each: return
  `503 Retry-After`/serve-cache-only/close-streams/skip-expensive-queries. Operator flips via
  `wrangler kv key put` or the CF API — **no deploy**.
- **Critical review:** one extra KV read per request, cacheable — cheap. `origin_protection_high` and
  `fly_egress_protection` map to CF rule toggles / fly ops rather than the Worker flag (document those as
  operator runbooks, not code). Ensure the flag *fails safe* (KV read error → normal serving, not
  accidental full-degrade).
- **Gate:** `test/`: with each flag set, the corresponding route returns the specified degraded response;
  flipping KV changes behavior within the cache TTL **without** a redeploy (manual verify).

### G2 — Kill-switch runbook
- **Surface:** repo (`lode/runbooks/`) · **Owner:** subagent · **Depends:** G1, B1, C1 · **Severity:** Low
- **Why:** switches are useless without a written "in an incident, do X" guide.
- **Change:** a runbook mapping each PRD symptom (cost spike, DDoS, CH overload, live-feed overload) to the
  exact flag/CF-rule to flip (PRD §16 tailored to Kalxas).
- **Gate:** runbook committed, links each switch to its concrete lever; passes `make docs-check`.

---

## Workstream H — Observability & cost alerting (PRD R10) — no new box

### H1 — Cloudflare-side cost/cache visibility
- **Surface:** cf-edge · **Owner:** operator · **Depends:** — · **Severity:** Medium
- **Why:** no visibility into cache-hit ratio, Worker invocations, DO ops, egress — the PRD §R10 questions.
  This needs **no origin infra** (CF Analytics/GraphQL + Logpush).
- **Change:** enable CF Analytics dashboards + a Logpush job (or GraphQL Analytics API pulls) for
  request/cache/Worker/DO metrics; set CF notification thresholds (billable usage, error rate).
- **Gate:** a dashboard/notification shows cache-hit ratio + Worker invocations; a synthetic burst moves
  the panels.

### H2 — Hetzner Robot traffic warnings
- **Surface:** owner · **Owner:** operator · **Depends:** — · **Severity:** Low
- **Why:** free egress/abuse early-warning the PRD §6.2 recommends.
- **Change:** enable hourly/daily/monthly traffic-warning emails for both boxes in Hetzner Robot.
- **Gate:** a test threshold fires an email.

### H3 — Caddy metrics + Prometheus on Box B (uses existing capacity)
- **Surface:** infra · **Owner:** subagent→operator · **Depends:** A2 · **Severity:** Medium
- **Why:** no Caddy metrics, no Prometheus, no rules today. Box B has more headroom than the memory-tight
  Box A — run a **lightweight** Prometheus there scraping both node-exporters (over the VLAN, per A2) +
  Caddy `metrics{per_host}`, feeding the **existing** Grafana on Box A.
- **Change:** `metrics { per_host }` in both Caddy blocks; a small Prometheus + alert rules on Box B;
  Grafana "Public Traffic Risk" dashboard (Caddy p95/5xx, origin bytes, CH query cost from
  `system.query_log`).
- **Critical review:** **do not** add Prometheus to Box A (competes with ClickHouse's `0.6×RAM` cap). Keep
  Prometheus retention small (it's an early-warning, not a TSDB archive). If Box B is also tight during a
  mainnet fold, gate this behind measured headroom — else this itself becomes a memory risk.
- **Gate:** Grafana shows Caddy p95 + CH query cost; an alert rule fires on a synthetic 5xx burst.

### H4 — ClickHouse query-cost logging surfaced
- **Surface:** infra/repo · **Owner:** subagent · **Depends:** H3 · **Severity:** Low
- **Why:** the PRD §13.3 monitoring queries over `system.query_log` answer "which template is expensive."
- **Change:** a Grafana panel / periodic export of the slow+expensive query report (`system.query_log`).
- **Gate:** the panel lists top queries by `query_duration_ms`/`read_bytes`.

---

## Workstream I — Secrets & identity hygiene (M-3, L-5, SPOFs, rename)

### I1 — Move sentry tokens off the JVM command line
- **Surface:** repo · **Owner:** subagent · **Depends:** — · **Severity:** Medium (M-3)
- **Why:** `SENTRY_COORDINATOR_TOKEN`/`SENTRY_COLLECTOR_TOKEN` land in `argv` via `-D…=value`
  (`entrypoint.sh:86-97`), readable via `/proc/<pid>/cmdline`, `ps`, crash dumps.
- **Change:** read them from env inside the agent, or pass via the existing `/data/sentry.properties`
  (0600) — never on argv.
- **Critical review:** confirm the agent's config loader reads env/properties for these keys before
  removing the `-D`. Redeploys the fly app.
- **Gate:** `cat /proc/$(pgrep -f sentry-agent)/cmdline | tr '\0' ' '` shows **no** token; capture still works.

### I2 — Set a real sentry HMAC secret (kill the default)
- **Surface:** owner · **Owner:** operator · **Depends:** — · **Severity:** Low (L-5)
- **Why:** `SentryConfig` defaults `hmac.secret` to `"bean-sentry-default-secret"` → peer-ids linkable
  across deployments if unset.
- **Change:** set a real `SENTRY_HMAC_SECRET` fly secret; consider making the agent **refuse to start** on
  the default in production (a small code change — optional I2b).
- **Gate:** the running agent's peer-id HMAC differs from the default-keyed value (or refuses to start on default).

### I3 — Rotate + split fleet-wide tokens
- **Surface:** owner · **Owner:** operator · **Depends:** D1 · **Severity:** Medium
- **Why:** the coordinator `AUTH_TOKEN` and the collector token (reused as edge bearer + ingest auth +
  chainhub push) are fleet-wide SPOFs with no rotation.
- **Change:** rotate both; **split** the thrice-reused collector token into distinct secrets per role;
  document a rotation cadence.
- **Critical review:** do **after** D1 (fail-closed) so a mid-rotation empty token can't silently open the
  coordinator. Coordinate the rotation window (edge + ingest must flip together).
- **Gate:** post-rotation, capture + ingest + chainhub still work; the old token is rejected.

### I4 — Fly app name decision
- **Surface:** owner · **Owner:** operator · **Depends:** — · **Severity:** Low
- **Status:** **DECIDED: keep `bean-sentry-preview`.**
- **Why:** the name is cosmetically stale, but the app's dedicated IPs are load-bearing in registered relay
  DNS. fly has no in-place rename, so renaming means a new app, new dedicated IPs, secret migration, and DNS
  churn for no functional gain.
- **Gate:** no action unless product requirements change. If they do, write a new migration plan that treats
  IP/DNS continuity as the risk.

---

## Workstream J — Resilience / DR (no new box) — drives HA Phase 0

Executes **Phase 0** of [kalxas-ha-standby-r2-restore-drill.md](kalxas-ha-standby-r2-restore-drill.md)
(the parts needing no second box). Do not duplicate that doc — this workstream is its task list.

### J1 — Verify whether any ClickHouse/event-log → R2 backup runs today
- **Surface:** infra/owner · **Owner:** subagent audit + operator · **Depends:** — · **Severity:** High (audit)
- **Why:** runbooks *describe* "cold exports + nightly backups to R2" but the SOTU infra pass found no such
  job — DR posture is **unknown**. This is task 0 of the HA plan.
- **Gate:** a written finding: backup exists (where/cadence) or does not.

### J2 — Continuous `events.cbor.log` → R2 ship
- **Surface:** infra/repo · **Owner:** subagent→operator · **Depends:** J1 · **Severity:** High
- **Why:** the per-sensor observation event stream is the **only non-re-derivable** dataset (bodies are in
  R2; dims rebuild from `bean-index`). Protecting it bounds RPO.
- **Change:** a systemd timer/sink that ships rotated `events.cbor.log` segments to R2 (content-addressed).
- **Gate:** new segments appear in R2 within the target RPO; a restore reads them back.

### J3 — Restore script + first R2-restore drill
- **Surface:** repo/infra · **Owner:** subagent + operator · **Depends:** J2 · **Severity:** High
- **Why:** a backup unproven by a restore is not a backup.
- **Change:** `scripts/` restore (schema → replay events → re-enrich from R2 → re-derive dims); run the
  drill on a **throwaway** box/VM (no permanent add); record measured RPO/RTO.
- **Gate:** the drill's acceptance predicate (HA doc §7) passes; a dated drill report is committed.

---

## Workstream K — Build / deploy reproducibility

### K1 — Codify the bean-index backend so a reboot can't revert it
- **Surface:** infra · **Owner:** subagent→operator · **Depends:** — · **Severity:** Medium
- **Why:** the live RocksDB projection fix relies on a **runtime** systemd drop-in
  (`BEAN_BACKEND=lsm`) that a reboot/`colmena apply` reverts (`bean-index.nix:326` default still `rocksdb`);
  cross-refs memory `bean-index-projection-gap`.
- **Change:** set the intended backend per network in `bean-index.nix` (source of truth), or land the
  projection-persistence fix so the override isn't needed; remove the drop-in once codified.
- **Critical review:** don't remove the drop-in until the codified backend is confirmed healthy on reopen
  (tie to the projection-repair work already tracked). This is config-source-of-truth hygiene, not a new
  feature.
- **Gate:** a simulated reboot (`systemctl restart`) keeps the intended backend + serves projections.

### K2 — Deploy integrity gate for app bundles
- **Surface:** repo · **Owner:** subagent · **Depends:** — · **Severity:** Medium
- **Why:** bean-index/sentry bundles are hand-`scp`'d out-of-band; a partial transfer crash-loops units
  (`deploy-index.sh` already checks 48 jars + `BeanIndexMain`, added after the 2026-07-02 corrupt-transfer
  incident). Extend the guard.
- **Change:** a checksum manifest per bundle + a post-restart health probe (the unit serves its health
  endpoint) before the deploy is declared success; fail loudly otherwise.
- **Gate:** a deliberately truncated bundle → the deploy aborts before flipping the pointer.

### K3 — Fix the `SENTRY_COLLECTOR_URL` config-source drift
- **Surface:** owner · **Owner:** operator · **Depends:** — · **Severity:** Low
- **Why:** the URL is declared in `fly.toml [env]` but live machines still read a shadowing fly **secret**
  (SOTU §9) — a fresh deploy could silently change the ingest target.
- **Change:** deploy the `[env]` value, then `fly secrets unset` the shadow, so there's one source of truth.
- **Gate:** `fly secrets list` shows no `SENTRY_COLLECTOR_URL`; the agent ships events to the `[env]` URL.

---

## 10. Dependency DAG & wave plan

```
Wave 0 (config-only, no deps — start immediately, fully parallel):
  A1  A2  A3  A6   C2   D1  D2   E1 E2 E3 E4 E5   F1 F2   G1   H1 H2   I1   J1   K1 K2 K3   B1(log-mode) B3(worker-half)

Wave 1 (unblocked by Wave 0):
  A4a→A4b→A4c→A4d        (cert → orange-cloud → firewall; strict order)
  C3  (needs C2)          C1 (needs C2, C3)
  D3 (needs D2)  D4 (needs D1)
  F3 (needs F2)
  H3 (needs A2)  H4 (needs H3)
  J2 (needs J1) → J3 (needs J2)
  I3 (needs D1)
  B1(enforce) (needs its own log-mode measurement)

Wave 2 (needs Box B behind CF):
  B2 (needs A4)   B4 (needs A4)
  G2 (needs G1,B1,C1)

Owner-gated, schedulable any time (coordinate windows):
  A4a A4c A4d  B1 B2 B4  H1 H2  I2 I3 I4  J1 J3(apply)  K3
```

**Critical path:** `A4a → A4b → A4c → A4d → B2/B4` (perimeter for Box B). The security-critical items
(`D1, D2, D3, F1`) are **off** the critical path — do them in Wave 0 immediately; they don't wait on the
CF migration.

### Phase-exit quality gates (a wave doesn't close until…)

- **Wave 0 exit:** `make verify-infra` passes A1/A2 probes; all Wave-0 `test/` suites green; the coordinator
  and API workers deploy with the D4 preflight; no security regression in `sentry-api-cf`/`coordinator-cf`.
- **Wave 1 exit:** origins refuse non-CF on the locked paths/hosts; ClickHouse rejects an over-broad query
  under the new profile while every measured panel query stays under limits; CSP present + SPA functional;
  the first R2-restore drill passed; enforce-mode rate limits live with no false-positive on normal load.
- **Wave 2 exit:** Box B public APIs are CF-fronted, rate-limited, cached; the kill-switch runbook is
  exercised in a game-day (flip each switch, confirm effect, revert).
- **Overall acceptance:** §14.

---

## 11. Flat task table (current status annotated)

| ID | Task | Surface | Owner | Depends | Sev | Status |
|---|---|---|---|---|---|---|
| A1 | Caddy CF-allowlist on `/clickhouse` | infra | sub→op | — | High | done/live |
| A2 | node-exporter → VLAN-only | infra | sub→op | — | Med | done/live |
| A3 | Close public `:5201`; review SSH scope | infra | sub→op | — | Med | done/live |
| A4a | CF DNS-edit API token | owner | op | — | High | operator-gated |
| A4b | Box B Caddy ACME → DNS-01/Origin CA | infra | sub→op | A4a | High | blocked by A4a |
| A4c | Orange-cloud `*.idx`/`*.kalxas.rest` | owner | op | A4b | High | operator-gated |
| A4d | Firewall Box B :443 → CF ranges + AOP | infra | sub→op | A4c | High | blocked by A4c |
| A5 | Ingest CF-Tunnel decision note | repo | sub | — | Low | done/deferred |
| A6 | Audit `default`/`sentry_anchor` grants | infra | sub→op | — | Med | done; deeper default-user change parked |
| B1 | CF rate-limits: Worker `/v1`+`/mcp` | cf-edge | op | — (measure) | High | operator-gated |
| B2 | CF rate-limit+WAF: Box B APIs | cf-edge | op | A4 | High | operator-gated |
| B3 | Cache-key-on-path + reject unknown params | cf-edge+repo | op+sub | — | High | repo half done/tested; edge rule operator-gated |
| B4 | Edge-cache Box B read APIs | cf-edge | op | A4 | Med | operator-gated |
| C1 | CH `max_*` limits + real quota | infra | sub→op | C2,C3 | High | done/live for `sentry_readonly` |
| C2 | Measure per-route query cost | repo | sub | — | High | done |
| C3 | Time-window unbounded panels | repo | sub | C2 | Med | done |
| D1 | Coordinator fail-closed on missing token | repo | sub | — | Crit | done/tested |
| D2 | Bound claim/put size + item count | repo | sub | — | High | done/tested |
| D3 | Content-address verify (enricher-first) | repo | sub | D2 | Crit | partial: D3a done, propagation/API refusal open |
| D4 | Deploy preflight (coordinator+API) | repo | sub | D1 | Med | done |
| E1 | `/v1/stream` admission control | repo | sub | — | High | done/tested |
| E2 | Self-guard `pair` in 2 SQL builders | repo | sub | — | Med | done/tested |
| E3 | Sanitize public error responses | repo | sub | — | Med | done/tested |
| E4 | Timeouts on coordinator fetch + cron | repo | sub | — | Med | done/tested |
| E5 | Scope write-route CORS | repo | sub | — | Med | done/tested |
| F1 | Escape dynamic fields in observatory | repo | sub | — | High | done/tested |
| F2 | Extract inline scripts to assets | repo | sub | — | Med | done |
| F3 | Strict CSP | repo | sub | F2 | Med | done/live-verified |
| G1 | KV-backed degrade flags in Worker | repo+owner | sub+op | — | Med | done/tested |
| G2 | Kill-switch incident runbook | repo | sub | G1,B1,C1 | Low | done; edge switches still operator-gated |
| H1 | CF analytics + Logpush + notifications | cf-edge | op | — | Med | operator-gated |
| H2 | Hetzner Robot traffic warnings | owner | op | — | Low | operator-gated |
| H3 | Caddy metrics + Prometheus on Box B | infra | sub→op | A2 | Med | done/live |
| H4 | CH query-cost panel | infra/repo | sub | H3 | Low | done; UI spot-check requested |
| I1 | Tokens off JVM argv | repo | sub | — | Med | done/tested |
| I2 | Real sentry HMAC secret | owner | op | — | Low | operator-gated |
| I3 | Rotate + split fleet tokens | owner | op | D1 | Med | operator-gated |
| I4 | Fly app name decision | owner | op | — | Low | decided: keep `bean-sentry-preview` |
| J1 | Verify CH/event backup exists today | infra/owner | sub+op | — | High | done: no off-box backup found |
| J2 | Continuous `events.cbor.log` → R2 | infra/repo | sub→op | J1 | High | operator-gated on R2/write token |
| J3 | Restore script + first drill | repo/infra | sub+op | J2 | High | blocked by J2 |
| K1 | Codify bean-index backend | infra | sub→op | — | Med | done |
| K2 | Deploy integrity gate for bundles | repo | sub | — | Med | done |
| K3 | Fix `SENTRY_COLLECTOR_URL` drift | owner | op | — | Low | done/verified no drift |

---

## 12. Verification harness (`make verify-infra`)

Add `scripts/infra-harden-verify.sh` + a `verify-infra` make target that encodes the acceptance probes as
CI-able checks (mirrors the repo's `make verify-rules` culture). Probes: direct-IP/non-CF request to a
locked path → 403 (A1/A4d); `:9100` not publicly reachable (A2); `?x=` doesn't bust an immutable route +
unknown param → 400 (B3); a burst trips 429 (B1/B2); an over-broad ClickHouse query is rejected (C1); the
CSP header is present (F3); a coordinator PUT without a valid capability → 4xx and (staging) fail-closed on
missing token (D1); each kill-switch flag flips behavior (G1). Each task's **Gate** above names its probe;
`verify-infra` is the phase-exit aggregate.

---

## 13. Explicitly deferred (needs a new Hetzner box — future follow-up)

- ClickHouse **replication** (`ReplicatedMergeTree` + Keeper) / a warm **standby** / moving ClickHouse
  off Box A — HA Options B/C in [kalxas-ha-standby-r2-restore-drill.md](kalxas-ha-standby-r2-restore-drill.md)
  §6, Phase 2. (This blueprint delivers the backup + drill — Phase 0 — which is the prerequisite anyway.)
- A dedicated **monitoring host** (we run a lightweight Prometheus on existing Box B instead — H3).
- Splitting ClickHouse and the validators onto separate boxes to end the Box A memory triple-contention
  (SOTU obs #6) — a placement change that needs a second box.

---

## 14. Overall acceptance criteria

- [ ] Direct-to-origin access on the locked paths/hosts fails from the public internet; node-exporter is
      VLAN-only (A1, A2, A4d).
- [ ] Every expensive public route (Worker `/v1`+`/mcp`, Box B APIs) is rate-limited at the edge; immutable
      routes reject cache-busting (B1, B2, B3).
- [ ] ClickHouse rejects unbounded queries via server-side `max_*` + a real quota, with **no** measured
      panel regression (C1, C2, C3).
- [ ] The coordinator fails closed on a missing token, bounds claim/put, and mismatched-hash bodies are
      not served as verified (D1 and D2 are done; D3 propagation/API refusal remains open).
- [ ] The observatory escapes all dynamic fields and ships a strict CSP (F1, F2, F3).
- [ ] An operator can enable cache-only / analytics-degraded / live-feed-degraded / clickhouse-protection
      **without a deploy**, per a tested runbook (G1, G2).
- [ ] Cost/traffic/cache/latency are observable and alert (H1, H2, H3); the crown-jewel event stream is
      continuously backed to R2 with a **proven** restore (J1, J2, J3).
- [ ] No secret is on a process command line; fleet tokens are rotated/split (I1, I3).
- [ ] `make verify-infra` is green in CI (§12).

---

## References
- [2026-07-03-kalxas-platform-state-of-the-union.md](../reports/2026-07-03-kalxas-platform-state-of-the-union.md) — the findings this plan executes.
- [kalxas-ddos-cost-latency-protection-prd.md](kalxas-ddos-cost-latency-protection-prd.md) — R1–R10 / kill switches / §18 (the target).
- [kalxas-ha-standby-r2-restore-drill.md](kalxas-ha-standby-r2-restore-drill.md) — DR follow-up (Workstream J = its Phase 0).
- Prior audits: [2026-06-25-kalxas-sentry-web-security-audit.md](../reports/2026-06-25-kalxas-sentry-web-security-audit.md), [2026-07-03-relay-sentry-code-security-audit.md](../reports/2026-07-03-relay-sentry-code-security-audit.md).
- Infra (external): `~/Projects/zw3rk/infra/ops/modules/{basics,monitoring,clickhouse-ro,sentry-ingest,bean-index}.nix`, `hosts/x86_64-{intelligence,idx}.nix`.
- Code anchors: `cloud/coordinator-cf/src/worker.ts`, `cloud/sentry-api-cf/src/{worker,rest,panels,clickhouse,chain-hub-do,mcp,block-contents}.ts`, `cloud/sentry-api-cf/public/{index.html,panel-format.js}`, `cloud/sentry-fly/{fly.toml,entrypoint.sh}`, `config/sentry-clickhouse/{schema.sql,load.sh}`, `scripts/deploy-index.sh`.
