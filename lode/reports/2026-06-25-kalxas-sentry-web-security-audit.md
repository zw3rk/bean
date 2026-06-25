---
type: Audit
title: "Kalxas sentry web interfaces security audit"
---

# Kalxas sentry web interfaces security audit

**Date:** 2026-06-25
**Repository audited:** `cardano-bean`
**Revision at review:** `9b4d23d5`
**Scope:** Kalxas/sentry web-facing surfaces: the Cloudflare sentry API and UI, the
Cloudflare raw-body coordinator, the JDK ingest/coordinator services used behind proxy
deployments, the Fly sentry edge deployment, ClickHouse-facing query paths, and the
deployment material that carries tokens into those services.
**Method:** read-only source audit with line-level verification of the web/API entry
points, auth boundaries, token handling, public streaming behavior, ClickHouse query
construction, raw-body upload flow, and deployment scripts. No code was changed as part
of the audit.

---

## Executive summary

The Kalxas sentry web stack is directionally well separated: the public API mostly uses a
read-only ClickHouse user, the live ingest push path is bearer-gated and fails closed when
its token is absent, the JDK servers default to loopback/proxied operation, local spools are
bounded, and Nix systemd services apply useful hardening.

The main risk is not classic SQL injection or an obvious committed production secret. The
main risk is that several public or semi-public surfaces can be used as control and cost
levers:

- The browser UI trusts too much chain/ClickHouse text and renders it with `innerHTML`.
- The Cloudflare coordinator fails open if its auth secret is omitted.
- Coordinator claim/PUT paths lack hard size, item-count, and content-address checks.
- Public live streaming can keep Durable Objects hot and cause repeated ClickHouse polling.
- Several deployment paths still pass tokens through JVM command-line properties.

The most urgent work is therefore: fix UI escaping/CSP, make coordinator auth fail closed,
bound coordinator claim/PUT work, and add admission/rate/cost controls around live streams.

---

## Finding summary

| ID | Severity | Area | Defect |
|---|---:|---|---|
| KSW-01 | High | Public UI | DOM XSS risk from unescaped `innerHTML` rendering of chain/DB data |
| KSW-02 | High | Coordinator auth | Cloudflare coordinator fails open when `AUTH_TOKEN` is missing |
| KSW-03 | High | Coordinator cost | Unbounded claim batch size/cardinality drives R2 and Worker cost |
| KSW-04 | High | Coordinator integrity/cost | PUT accepts broad `raw/` keys and unchecked body content/size |
| KSW-05 | High | Streaming API | Public WS/SSE endpoint can keep Durable Objects and ClickHouse polling hot |
| KSW-06 | Medium | Public API | Backend error text is returned to public clients |
| KSW-07 | Medium | Secret handling | Fly/Nix agent tokens are passed through JVM command-line/system properties |
| KSW-08 | Medium | Public TCP | Fly sentry exposes raw N2N TCP ports as a resource-exhaustion surface |
| KSW-09 | Medium | ClickHouse | Public/panel query cost depends on timeouts more than server-side quotas/rollups |
| KSW-10 | Medium | Stream ingest | If stream ingest token leaks, pushed rows are only lightly validated |
| KSW-11 | Low | Alerts | Telegram bot token appears in request URL path by API design |
| KSW-12 | Low | Async push | ChainHub push can accumulate async HTTP requests under downstream stalls |
| KSW-13 | Low | Configuration | Sentry HMAC secret has a static default placeholder |
| KSW-14 | Low | Operations | Fly documentation and live config have drifted |

---

## Detailed findings

### KSW-01: DOM XSS risk in the public sentry UI

**Severity:** High

**Affected files:**

- `cloud/sentry-api-cf/public/index.html`
- `cloud/sentry-api-cf/public/chain-render.js`

**Evidence:**

The SPA uses `innerHTML` with values that originate in ClickHouse, on-chain data, pool
metadata, script labels, token names, sensor identifiers, network names, and validation
reject reasons.

Examples:

- Generic row renderer writes cells directly: `index.html:177-184`.
- Tx validation reject reasons are sliced and inserted as HTML: `index.html:240-243`.
- Sensor IDs and network values are rendered through HTML templates: `index.html:295-304`.
- Block detail renders pool ticker/name and producer metadata through HTML: `index.html:332-360`.
- Tx detail renders addresses, token labels, redeemer data, and script labels through HTML:
  `index.html:412-435`.

`chain-render.js` has a local escaping helper for SVG rendering, but the main page does not
apply the same default rule everywhere.

**Impact:**

An attacker who can get malicious text into any displayed field can execute JavaScript on
`sentry.kalxas.com`. Candidate data paths include token names, pool metadata, validation
reject strings, script labels, network/sensor identifiers, or any future ClickHouse-derived
string surfaced by the UI.

There are no obvious long-lived browser credentials in the UI, but this is still a real
security issue: XSS can deface the observatory, phish operators, issue same-origin requests
to public APIs, open many live streams from visitor browsers, and turn the observatory into
a traffic amplification surface.

**Remediation:**

1. Add one small rendering rule: untrusted text must be inserted with `textContent`, never
   string-concatenated into `innerHTML`.
2. Replace `rows()` with DOM construction or a renderer that escapes every cell by default.
3. Replace tx-detail/block-detail template strings with element creation helpers.
4. Keep `innerHTML` only for static markup or for strings whose dynamic fields have already
   been escaped by a shared helper.
5. Add a strict CSP after the inline script has been moved to a separate asset:
   `default-src 'self'; script-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'`.
6. Add browser/unit tests with representative malicious strings in token names, pool names,
   reject reasons, sensor IDs, and script labels.

---

### KSW-02: Cloudflare coordinator fails open when `AUTH_TOKEN` is missing

**Severity:** High

**Affected files:**

- `cloud/coordinator-cf/src/worker.ts`
- `sentry-coordinator/src/main/java/io/papermoon/sentry/coordinator/CoordinatorServer.java`

**Evidence:**

The Cloudflare coordinator protects bloom and claim endpoints only when `env.AUTH_TOKEN` is
present. If the secret is missing, the auth gate is skipped. The same missing-secret state
also causes PUT capability signing to use a dev signature path.

Relevant code:

- Cloudflare auth gate: `cloud/coordinator-cf/src/worker.ts:53-61`.
- Cloudflare PUT handling before the bearer gate: `worker.ts:45-47`, `worker.ts:111-126`.
- Cloudflare dev signing behavior: `worker.ts:159-162`.
- JDK coordinator also has an empty-token dev mode, but it refuses unauthenticated
  non-loopback binds: `CoordinatorServer.java:66-74`, `CoordinatorServer.java:192-198`.

**Impact:**

On the public Worker, a missing Wrangler secret can silently convert the coordinator from a
private claim/capability service into an unauthenticated R2 write and cost endpoint. This is
high-risk because secret omission is a common deployment failure mode.

**Remediation:**

1. Change the Cloudflare coordinator default to fail closed when `AUTH_TOKEN` is unset.
2. Add an explicit `ALLOW_UNAUTHENTICATED_DEV=true` or `ENVIRONMENT=dev` escape hatch for
   local development only.
3. Make production/public routes return `503 auth not configured` if `AUTH_TOKEN` is absent.
4. Add a smoke test or deployment check that confirms `AUTH_TOKEN` is configured before
   publishing `coordinator.kalxas.com`.
5. Mirror the explicit dev-mode naming in the JDK coordinator so operators cannot confuse
   "empty token" with a supported production mode.

---

### KSW-03: Coordinator claim batch size and cardinality are unbounded

**Severity:** High

**Affected files:**

- `cloud/coordinator-cf/src/worker.ts`
- `cloud/coordinator-cf/src/claim.ts`

**Evidence:**

`POST /v1/bodies/claim` reads the entire request body with `arrayBuffer()`, decodes a CBOR
claim set, and performs an R2 `head()` call for each item. The Cloudflare claim path does
not enforce:

- request body byte limit,
- maximum number of claim items,
- network name grammar,
- id byte length,
- accepted kind enum,
- per-request R2 operation budget.

Relevant code:

- Request body read and per-item R2 `head()`: `cloud/coordinator-cf/src/worker.ts:92-109`.
- Claim decoder: `cloud/coordinator-cf/src/claim.ts:31-42`.
- `kindName()` maps every non-block kind to tx: `claim.ts:58-60`.

**Impact:**

With a leaked coordinator token, or if KSW-02 occurs, an attacker can send large claim
batches that force Worker CPU and R2 Class A/read operations. This is a direct runaway-cost
risk. It can also delay legitimate sentry uploads.

**Remediation:**

1. Reject requests with missing or excessive `Content-Length`.
2. Enforce a hard byte cap before `arrayBuffer()`, aligned with the expected claim batch
   size. Start conservatively, for example 256 KiB or 1 MiB.
3. Add decoder-level limits: maximum networks per request if that is ever supported,
   maximum items per request, accepted kind values only, and exact id sizes.
4. Validate network names with the same grammar as the sentry API.
5. Stop mapping unknown kinds to tx; reject unknown kind values.
6. Return `413` for oversized batches and `400` for malformed/over-cardinality batches.
7. Add metrics for claim item count, R2 heads per request, rejected oversize claims, and
   per-token claim rate.

---

### KSW-04: Coordinator PUT accepts broad keys and unchecked body content/size

**Severity:** High

**Affected files:**

- `cloud/coordinator-cf/src/worker.ts`
- `cloud/coordinator-cf/src/bloom-do.ts`

**Evidence:**

`PUT /v1/bodies/put` validates the capability signature and requires the object key to start
with `raw/`, but it does not enforce a strict key grammar, body size, or content-address
relationship between the uploaded body and the claimed key.

Relevant code:

- PUT path and broad `raw/` prefix check: `cloud/coordinator-cf/src/worker.ts:111-126`.
- Public GET path validates a stricter public suffix: `worker.ts:133-145`.
- Bloom update trusts key-derived ids after successful PUT: `cloud/coordinator-cf/src/bloom-do.ts:44-52`.

**Impact:**

With a valid capability, leaked token, or KSW-02 fail-open condition, an attacker can store
arbitrary objects under broad `raw/` prefixes and consume R2 storage/write budget. If body
content is not verified against the content-addressed path, the coordinator can also serve
incorrect raw bodies for a claimed hash.

**Remediation:**

1. Enforce one canonical key regex for PUT and GET, for example
   `raw/<network>/<block|tx>/<hex-id>` with bounded network and exact id lengths.
2. Reject all keys that do not match the public GET grammar.
3. Enforce a body byte cap before upload. The README notes Cardano bodies are small
   enough for Worker-proxy PUT; use that expected maximum plus a narrow margin.
4. Verify the body hash/id matches the key before writing to R2.
5. Write to a temporary key first if verification requires buffering, then commit to the
   final immutable key.
6. Reject duplicate writes where content differs from an existing object.
7. Add R2 lifecycle and quota alerts specifically for `raw/` growth and PUT rate.

---

### KSW-05: Public live streaming can keep Durable Objects and ClickHouse polling hot

**Severity:** High

**Affected files:**

- `cloud/sentry-api-cf/src/worker.ts`
- `cloud/sentry-api-cf/src/chain-hub-do.ts`
- `cloud/sentry-api-cf/src/panels.ts`

**Evidence:**

`/v1/stream` is public over WebSocket/SSE. The Worker routes stream clients to a per-network
Durable Object. While clients are present, the Durable Object polls ClickHouse every 2 seconds
and refreshes panel data every 15 seconds.

Relevant code:

- Public stream routing: `cloud/sentry-api-cf/src/worker.ts:104-115`.
- DO alarm timing constants: `cloud/sentry-api-cf/src/chain-hub-do.ts:25-33`.
- Active client/alarm loop: `chain-hub-do.ts:224-265`.
- Panel fan-out queries: `cloud/sentry-api-cf/src/panels.ts:318-343`.

There is no application-level per-IP cap, per-network cap, per-DO client cap, or admission
control. REST endpoints benefit from short edge caching; streaming does not.

**Impact:**

An unauthenticated client, or many clients, can keep all network stream Durable Objects hot,
causing continuous Worker/DO execution and ClickHouse queries. This is a DDoS and
runaway-cost risk. It also creates a browser-amplified attack path if KSW-01 is exploited.

**Remediation:**

1. Add a per-DO maximum active clients count and reject excess clients with a clear status.
2. Track and cap SSE clients separately from WebSocket clients.
3. Add Cloudflare WAF/rate rules for `/v1/stream`, including per-IP connection-rate limits.
4. Consider a lightweight public stream token, Turnstile-style gate, or same-site UI-issued
   short token if the stream does not need to be raw-public.
5. Cache panel snapshots in KV/R2/DO storage so each active network does not trigger the full
   query set every 15 seconds.
6. Increase polling intervals or degrade panel refresh under high connection counts.
7. Add metrics: active clients, rejected clients, alarm executions, query count per network,
   and ClickHouse time per panel refresh.

---

### KSW-06: Public APIs return backend error details

**Severity:** Medium

**Affected files:**

- `cloud/sentry-api-cf/src/clickhouse.ts`
- `cloud/sentry-api-cf/src/worker.ts`
- `cloud/coordinator-cf/src/worker.ts`

**Evidence:**

ClickHouse non-OK responses are included in thrown error messages, truncated to 200 bytes,
and the Worker returns `e.message` to public clients.

Relevant code:

- ClickHouse error construction: `cloud/sentry-api-cf/src/clickhouse.ts:37-39`.
- Public API catch block: `cloud/sentry-api-cf/src/worker.ts:446-448`.
- Coordinator public catch block: `cloud/coordinator-cf/src/worker.ts:63-65`.

**Impact:**

This can disclose schema names, query fragments, upstream routing details, and internal
failure modes. It is unlikely to leak ClickHouse passwords directly, but it improves attacker
feedback and makes targeted probing easier.

**Remediation:**

1. Return generic public errors such as `502 upstream query failed` or `500 internal error`.
2. Generate a short request id and include only that id in the public response.
3. Log the detailed upstream error privately with the request id.
4. Keep validation errors specific only when they are created locally from public input.

---

### KSW-07: Tokens are passed through JVM command-line/system properties

**Severity:** Medium

**Affected files:**

- `cloud/sentry-fly/entrypoint.sh`
- `nix/bean-sentry-image.nix`
- `nix/bean-sentry-module.nix`
- `sentry-agent/src/main/java/io/papermoon/sentry/SentryConfig.java`

**Evidence:**

The Fly entrypoint builds `SENTRY_AGENT_OPTS` with token-bearing `-D` properties:

- Coordinator token: `cloud/sentry-fly/entrypoint.sh:91`.
- Collector token: `cloud/sentry-fly/entrypoint.sh:96`.

The Nix image examples also show token-bearing JVM options, and the NixOS module has a good
`authTokenFile` pattern for ingest but no first-class agent token-file options.

Relevant code:

- Fly entrypoint: `cloud/sentry-fly/entrypoint.sh:86-97`.
- Nix image example: `nix/bean-sentry-image.nix:9-14`.
- Nix module agent options: `nix/bean-sentry-module.nix:61-86`.
- Ingest token-file pattern: `nix/bean-sentry-module.nix:205-209`, `nix/bean-sentry-module.nix:274-280`.

**Impact:**

Tokens in command-line arguments can leak through `ps`, JVM diagnostics, crash reports,
support bundles, platform introspection, or accidental logs. This is a token-leakage risk
even if the host is otherwise single-tenant.

**Remediation:**

1. Add environment-variable or file-based secret loading to `SentryConfig`.
2. Prefer files under `/run/secrets` or Fly secrets mounted/read into process memory without
   placing token values in argv.
3. Add NixOS options: `collectorTokenFile`, `coordinatorTokenFile`, and `hmacSecretFile`.
4. Update Fly entrypoint to pass only non-secret JVM properties on the command line.
5. Remove token-bearing examples from Nix image comments and docs.
6. Add a deployment check that `ps eww` or equivalent does not show sentry tokens.

---

### KSW-08: Public Fly N2N TCP services are an external resource-exhaustion surface

**Severity:** Medium

**Affected files:**

- `cloud/sentry-fly/fly.toml`
- `sentry-protocol/src/main/java/io/papermoon/sentry/SentryInbound.java`
- `sentry-protocol/src/main/java/io/papermoon/sentry/SentryFollower.java`

**Evidence:**

Fly exposes public TCP services for the sentry edge instance:

- Public services: `cloud/sentry-fly/fly.toml:43-61`.
- Inbound sentry listener: `SentryInbound.java:22-39`.
- Per-connection protocol workers: `SentryFollower.java:320-375`.

This may be intentional for Ouroboros N2N observation, but it is still a public raw TCP
attack surface.

**Impact:**

Remote peers can consume connection slots, protocol workers, memory, bandwidth, and CPU.
The main risk is not token leakage; it is DDoS and sentry availability/cost. This also
increases pressure on the agent's spool and upload loops.

**Remediation:**

1. Verify hard global connection limits and per-IP/per-prefix limits at the RelayServer or
   network-mux layer.
2. Enforce handshake, read-progress, and write-progress deadlines.
3. Ensure mini-protocol state timeouts exist for idle or slow peers.
4. Add Fly/network firewall or proxy rules where possible.
5. Alert on connection count, accept rate, failed handshakes, per-peer bandwidth, and memory.
6. Keep the public ports documented as public production attack surface, not outbound-only.

---

### KSW-09: ClickHouse query cost is not sufficiently governed at the public boundary

**Severity:** Medium

**Affected files:**

- `cloud/sentry-api-cf/src/clickhouse.ts`
- `cloud/sentry-api-cf/src/panels.ts`
- `cloud/sentry-api-cf/src/chain-sql.ts`

**Evidence:**

The Worker applies a 12 second client-side query timeout, and many request parameters are
validated and clamped. However, several panel queries aggregate broad event history, and
`fetchPanels()` runs a set of queries in parallel for active streams.

Relevant code:

- Worker query timeout: `cloud/sentry-api-cf/src/clickhouse.ts:17-22`.
- Panel query set: `cloud/sentry-api-cf/src/panels.ts:318-343`.
- Network/panel aggregation examples: `panels.ts:30-108`.
- Network/minute validation helpers: `cloud/sentry-api-cf/src/chain-sql.ts:12-38`.

**Impact:**

Client-side timeouts stop the Worker from waiting forever, but they do not necessarily stop
ClickHouse work immediately or prevent concurrency/cost pressure. Public clients can combine
cache misses, many networks, and stream activation to increase query volume.

**Remediation:**

1. Put the public read user in a strict ClickHouse profile: `readonly`, max execution time,
   max memory, max rows read, max result rows, max concurrent queries, and per-user quotas.
2. Add server-side query settings to every public query, not only client-side aborts.
3. Materialize common panel aggregates into rollup tables.
4. Cache panel snapshots outside ClickHouse for stream refreshes.
5. Add per-endpoint metrics for query count, query duration, rows read, and cache hit rate.
6. Set separate lower quotas for public UI traffic and higher quotas for trusted internal
   maintenance jobs.

---

### KSW-10: Stream ingest token leak would allow low-quality pushed rows and fan-out

**Severity:** Medium

**Affected files:**

- `cloud/sentry-api-cf/src/worker.ts`
- `cloud/sentry-api-cf/src/chain-hub-do.ts`

**Evidence:**

`POST /v1/stream/ingest` is bearer-gated and fails closed when the token is unset. That is
good. After auth, the Durable Object accepts JSON rows with structural checks but limited
semantic validation.

Relevant code:

- Public ingest auth path: `cloud/sentry-api-cf/src/worker.ts:86-102`.
- Constant-time-ish auth helper that fails closed on empty token:
  `cloud/sentry-api-cf/src/chain-hub-do.ts:103-120`.
- Pushed row validation: `chain-hub-do.ts:425-454`, `chain-hub-do.ts:523-536`.

**Impact:**

If `STREAM_INGEST_TOKEN` leaks, an attacker can push nonsensical rows, large JSON bodies, or
high-frequency updates into the live stream fan-out. This is not a public unauthenticated
bug, but it increases the consequence of token leakage.

**Remediation:**

1. Enforce `Content-Length` and JSON body size limits before parsing.
2. Add numeric sanity bounds for slot, height, timestamps, sizes, and counts.
3. Reject unknown networks or networks not configured for streaming.
4. Add per-token or per-source rate limiting.
5. Add replay/drop logic for stale pushed rows.
6. Rotate `STREAM_INGEST_TOKEN` after moving all other tokens out of argv/env leakage paths.

---

### KSW-11: Telegram bot token is embedded in outbound request URL path

**Severity:** Low

**Affected file:**

- `cloud/sentry-api-cf/src/worker.ts`

**Evidence:**

Telegram's bot API places the token in the request path:

- `cloud/sentry-api-cf/src/worker.ts:161-168`.

**Impact:**

No local code logs the URL directly, but full URLs can appear in provider traces, debugging
logs, or future instrumentation. This is a low-probability token leakage path.

**Remediation:**

1. Ensure Worker logs never include full outbound URLs.
2. Keep the Telegram bot token scoped to alerting only.
3. Rotate the token if full egress URLs may have been collected by debugging tools.
4. Consider moving alerts to a provider that supports token-in-header auth if this becomes a
   strict compliance requirement.

---

### KSW-12: ChainHub push can accumulate async HTTP requests under downstream stalls

**Severity:** Low

**Affected file:**

- `sentry-ingest/src/main/java/io/papermoon/sentry/ingest/ChainHubPushSink.java`

**Evidence:**

`ChainHubPushSink` sends live chain hub updates asynchronously and logs failures, but it does
not appear to bound in-flight async requests.

Relevant code:

- Async send path: `sentry-ingest/src/main/java/io/papermoon/sentry/ingest/ChainHubPushSink.java:95-105`.

**Impact:**

The event source is block-header-paced, so this is not a high-rate transaction firehose, but
under downstream stalls many futures can accumulate. This is a small memory/resource risk and
can obscure the true health of stream publishing.

**Remediation:**

1. Add a small semaphore or atomic in-flight counter.
2. Drop or coalesce updates when the in-flight limit is reached.
3. Expose counters for pushed, failed, dropped, and currently in-flight updates.
4. Use a bounded executor if a custom executor is introduced.

---

### KSW-13: Sentry HMAC secret has a static default placeholder

**Severity:** Low

**Affected files:**

- `sentry-agent/src/main/java/io/papermoon/sentry/SentryConfig.java`
- `config/sentry.properties.example`

**Evidence:**

The agent has a default HMAC secret string if one is not configured. The example config also
shows a placeholder.

Relevant code:

- Default: `sentry-agent/src/main/java/io/papermoon/sentry/SentryConfig.java:157-164`.
- Example placeholder: `config/sentry.properties.example:61-63`.

**Impact:**

This does not directly expose API tokens, but it can make peer identifiers linkable across
deployments and weakens privacy assumptions if operators forget to configure a real rotating
secret.

**Remediation:**

1. Fail startup in production profiles if the HMAC secret is absent or still the placeholder.
2. Support `hmacSecretFile` in deployment modules.
3. Document rotation cadence and key id handling.
4. Add a startup warning in local/dev mode when the placeholder is used.

---

### KSW-14: Fly documentation and live configuration have drifted

**Severity:** Low

**Affected files:**

- `cloud/sentry-fly/README.md`
- `cloud/sentry-fly/fly.toml`
- `cloud/sentry-fly/entrypoint.sh`
- `nix/bean-sentry-module.nix`

**Evidence:**

The Fly README describes an outbound-only/no-service posture, while `fly.toml` exposes public
TCP services and configures collector/coordinator URLs. The README also diverges from current
heap settings. The Nix module profile enum does not include the profile used by Fly.

Relevant code/docs:

- README outbound-only language: `cloud/sentry-fly/README.md:6-8`.
- README trial/local spool language: `cloud/sentry-fly/README.md:37-50`.
- Live Fly env/services: `cloud/sentry-fly/fly.toml:15-61`.
- Entry heap settings: `cloud/sentry-fly/entrypoint.sh:81-84`.
- Nix profile enum: `nix/bean-sentry-module.nix:149-152`.

**Impact:**

Docs drift causes operational security mistakes: operators may believe a deployment has no
public inbound surface or no collector credentials when it actually does.

**Remediation:**

1. Update the Fly README to describe the current public TCP services and collector/coordinator
   behavior.
2. Document all required secrets and confirm they are not passed through argv.
3. Add `global-dedup` or equivalent current profiles to the Nix module if it is supported.
4. Add a deployment checklist that compares docs, `fly.toml`, entrypoint flags, and runtime
   process arguments.

---

## Positive controls observed

- The public sentry API uses a read-only ClickHouse path for normal queries:
  `cloud/sentry-api-cf/src/clickhouse.ts:24-36`.
- The script-registry cron has a separate write credential path:
  `cloud/sentry-api-cf/src/clickhouse.ts:44-69`.
- Public stream ingest is bearer-gated and fails closed if its token is unset:
  `cloud/sentry-api-cf/src/worker.ts:86-102`,
  `cloud/sentry-api-cf/src/chain-hub-do.ts:103-120`.
- Network names, minute windows, and several path parameters are validated/clamped:
  `cloud/sentry-api-cf/src/chain-sql.ts:12-38`,
  `cloud/sentry-api-cf/src/worker.ts:237-250`.
- JDK ingest refuses unauthenticated non-loopback bind and caps request bodies:
  `sentry-ingest/src/main/java/io/papermoon/sentry/ingest/IngestServer.java:69-76`,
  `IngestServer.java:211-224`.
- JDK coordinator similarly refuses unauthenticated non-loopback bind:
  `sentry-coordinator/src/main/java/io/papermoon/sentry/coordinator/CoordinatorServer.java:66-74`.
- Agent spooling and body-capture queues are bounded, with raw/body data dropped before
  metadata where possible under pressure.
- Nix systemd services use useful hardening such as `NoNewPrivileges`, `ProtectSystem`,
  `ProtectHome`, and restricted write paths:
  `nix/bean-sentry-module.nix:38-49`.

---

## Priority remediation plan

### P0: Stop browser compromise and accidental open coordinator

1. Fix KSW-01 in the UI.
   - Add a shared `text()`/`cell()` DOM helper.
   - Convert `rows()`, block detail, tx detail, validation panels, sensor panels, and network
     selectors to `textContent` or escaped text.
   - Add malicious fixture strings for token name, pool name, reject reason, sensor id, and
     script label.
   - Move inline JS to a static asset.
   - Deploy a strict CSP after the inline JS is gone.

2. Fix KSW-02 in the Cloudflare coordinator.
   - Add explicit dev-mode env, for example `ALLOW_UNAUTHENTICATED_DEV`.
   - Return 503/401 when `AUTH_TOKEN` is absent and dev mode is not enabled.
   - Remove `sig=dev` behavior from public production paths.
   - Add a deployment smoke check for `coordinator.kalxas.com` that verifies protected routes
     reject missing auth.

### P1: Bound raw-body coordinator cost and integrity risks

3. Fix KSW-03 claim limits.
   - Add request byte caps before `arrayBuffer()`.
   - Add max item count.
   - Validate network/kind/id at decode time.
   - Reject unknown kinds instead of treating them as tx.
   - Add metrics for rejected oversize/over-cardinality claims and R2 heads per request.

4. Fix KSW-04 PUT limits.
   - Use one strict key grammar for PUT and GET.
   - Cap body size.
   - Verify content hash/id before writing.
   - Reject mismatched duplicate writes.
   - Add R2 write/storage/rate alerts.

### P2: Reduce public stream and query runaway costs

5. Fix KSW-05 live stream admission.
   - Add per-DO and per-IP client caps.
   - Add WAF/rate rules for `/v1/stream`.
   - Cache panel snapshots and reuse them across clients.
   - Add high-load degraded refresh behavior.

6. Fix KSW-09 ClickHouse quotas.
   - Add strict public user profile and quotas.
   - Add per-query server-side limits.
   - Materialize common panel aggregates.
   - Dashboard query count, rows read, memory, and timeout rates.

### P3: Reduce token-leak consequences

7. Fix KSW-07 secret handling.
   - Add file/env secret loading in agent config.
   - Add Nix token-file options for agent collector/coordinator/HMAC secrets.
   - Remove token values from Fly JVM argv.
   - Verify process listings do not expose tokens.

8. Fix KSW-10 stream ingest hardening.
   - Add body-size and semantic row validation.
   - Add source/token rate limits.
   - Add replay/staleness checks.
   - Rotate stream ingest token after the deployment path no longer leaks tokens in argv.

### P4: Harden external resource surfaces and clean up operations

9. Fix KSW-08 public TCP hardening.
   - Verify hard connection limits, per-prefix limits, and protocol progress timeouts.
   - Add operational alerts for accept rate, handshake failures, and memory.
   - Confirm Fly firewall/rate controls match the intended public exposure.

10. Fix KSW-06 error hygiene.
    - Return generic public errors with request ids.
    - Log detailed upstream errors privately only.

11. Fix KSW-12 async push bounds.
    - Add an in-flight cap and dropped/coalesced update metric.

12. Fix KSW-13 HMAC defaults.
    - Fail production startup on default/empty HMAC secret.
    - Add secret-file support and rotation documentation.

13. Fix KSW-11 Telegram token exposure.
    - Confirm no full egress URLs are logged.
    - Rotate token if debugging captured full URLs.

14. Fix KSW-14 documentation drift.
    - Update Fly README and deployment checklist to match the current public services,
      collector/coordinator use, profiles, and secret handling.

---

## Suggested acceptance criteria

The remediation work should be considered complete only when these checks pass:

1. A malicious string such as `<img src=x onerror=alert(1)>` renders inertly in every UI field
   that can receive chain, ClickHouse, pool, token, script, sensor, or reject-reason data.
2. A public coordinator deployment without `AUTH_TOKEN` refuses private endpoints.
3. Oversized and over-cardinality claim requests return `413` or `400` without unbounded R2
   operations.
4. PUT bodies with mismatched content/key hashes are rejected.
5. `/v1/stream` has documented and enforced per-IP/per-DO limits.
6. Public ClickHouse users have server-side quotas that remain effective even if Worker
   cache is bypassed.
7. `ps`/runtime diagnostics do not show collector, coordinator, stream ingest, or HMAC
   secrets.
8. Public API responses do not include raw ClickHouse or internal exception messages.
9. Fly docs accurately describe the public inbound services and required secrets.

