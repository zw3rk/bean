---
type: Report
title: "COORD / API findings — cloud Cloudflare Workers"
---

# COORD / API findings — cloud Cloudflare Workers

Scope: I read the full `src/` of both workers (no node_modules/test/.wrangler). Coordinator: `worker.ts`,
`claim.ts`, `cbor.ts`, `bloom.ts`, `bloom-do.ts`, `bloom-state.ts`. Sentry-api: `worker.ts`, `rest.ts`,
`clickhouse.ts`, `panels.ts`, `chain-sql.ts`, `chain-hub-do.ts`, `mcp.ts`, `block-contents.ts`,
`chain-model.ts`, `chain-types.ts`, `asset-label.ts`, `bech32.ts`, `blake2b.ts`. Also read both
`wrangler.toml` for auth/CORS/secret wiring. Focus: authz on write paths, R2 key injection, ClickHouse
injection, SSRF, DoS/unbounded bodies, CORS, and claim/upload contract replay/spoof.

> **2026-07-05 source refresh:** `COORD-1` remains open beyond the enricher-side mitigation. `COORD-2`,
> `COORD-3`, `API-1`, and `API-2` are fixed/superseded in current source and tests; their sections below
> are historical.

---

### [HIGH] Uploaded body bytes are never verified to hash to the claimed content-address id
- **ID:** COORD-1
- **Location:** cloud/coordinator-cf/src/worker.ts:123-139 (`putBody`), 103-121 (`claim`)
- **Category:** auth/trust-boundary
- **Confidence:** high
- **Description:** The store is described as content-addressed: `raw/<network>/<kind>/<idhex>` where
  `idhex` is meant to be the block/tx hash. But `putBody` writes `req.body` straight to R2
  (`await env.BUCKET.put(parsed.key, req.body)`) with **no check that `blake2b/sha256(body) === idHex`**.
  The signed PUT capability only binds `key` + `exp` (HMAC over `${key}\n${exp}`, line 214), so any
  holder of a valid capability can store **arbitrary bytes** under an id that claims to be a specific
  block/tx hash. The `claim` step also never sees the body — it only checks R2 `.head()` existence — so
  the first uploader for an id wins and the "content-addressed ⇒ idempotent double-PUT overwrites
  identical bytes" comment (line 134) is an unverified assumption.
- **Impact:** A sentry with the shared `AUTH_TOKEN` (or anyone who obtains one PUT URL) can poison the
  body store: serve fabricated CBOR under a legitimate-looking block/tx hash. Downstream consumers trust
  these bytes — the sentry-api enricher fetches them and decodes into `/v1/block-contents`,
  `/v1/tx-detail`, and the `#73` script registry that is then **written into ClickHouse**
  (worker.ts `populateScriptRegistry`). The public `/v1/bodies/<net>/block/<hash>` is content-addressed +
  `immutable` edge-cached (worker.ts:154), so a poisoned object is cached for a year and misattributed to
  a real hash. This breaks the integrity guarantee the whole R2 store rests on.
- **Recommendation:** In `putBody`, buffer the body (bounded, see COORD-3), compute the Cardano hash
  (blake2b-256 for a block; the tx-id hash for a tx) and reject with 422 unless it equals `parsed.idHex`.
  The `blake2b.ts` in sentry-api shows the primitive is already available; move/share it. If hashing on
  upload is too costly, at minimum bind the id into the capability and re-hash asynchronously, quarantining
  mismatches.

### [MEDIUM] PUT capability check is entirely skipped when AUTH_TOKEN is unset (fail-open)
- **ID:** COORD-2
- **Current status (2026-07-05):** **FIXED/SUPERSEDED** by fail-closed `authGate` and
  `coordinator-cf/test/auth-bounds.test.ts`.
- **Location:** cloud/coordinator-cf/src/worker.ts:129-133 (`putBody`), 51-59 (`claim`), 205-206 (`sign`)
- **Category:** auth/trust-boundary
- **Confidence:** high
- **Description:** Every auth gate is wrapped in `if (env.AUTH_TOKEN)`. When the secret is unset:
  `putBody` skips both the expiry and signature checks (`if (env.AUTH_TOKEN) { … }`), `claim` skips the
  bearer check, `/v1/known.bloom` skips it, and `sign()` returns the literal string `"dev"` (line 206).
  So a misconfigured/undeployed-secret worker is a **fully open, unauthenticated write endpoint** to R2 —
  anyone can `POST /v1/bodies/claim` to mint UPLOAD URLs (whose signature is `"dev"`) and `PUT` arbitrary
  bodies. This is fail-open: the safe default for a mutating route is fail-closed (reject when no secret is
  configured), as the sentry-api ingest path correctly does (`authMatches` returns false when the token is
  unset, chain-hub-do.ts:111).
- **Impact:** A deploy that forgets `wrangler secret put AUTH_TOKEN` (documented as a manual step in
  wrangler.toml) silently exposes the bucket to the public internet with no error. Combined with COORD-1,
  arbitrary content-poisoning with no credential at all.
- **Recommendation:** Fail closed: if `env.AUTH_TOKEN` is unset, reject all of `claim`/`put`/`known.bloom`
  with 503 (or 401). Never let `sign()` emit a constant. Mirror the sentry-api `authMatches` posture.

### [MEDIUM] Unbounded request bodies on claim + put (no size/count limit → DoS / R2 disk-fill)
- **ID:** COORD-3
- **Current status (2026-07-05):** **FIXED/SUPERSEDED** by claim/PUT byte caps, item cap, and
  `coordinator-cf/test/auth-bounds.test.ts`.
- **Location:** cloud/coordinator-cf/src/worker.ts:104 (`await req.arrayBuffer()`), 135 (`BUCKET.put(parsed.key, req.body)`); cloud/coordinator-cf/src/claim.ts:31-42 (`decodeClaimRequest` loop over attacker `n`)
- **Category:** wire-parsing/DoS | resource-exhaustion
- **Confidence:** high
- **Description:** `claim` does `new Uint8Array(await req.arrayBuffer())` with no `Content-Length` cap,
  then `decodeClaimRequest` reads an array header `n` and loops `n` times pushing items — `n` is
  fully attacker-controlled (a CBOR uint up to 2^53 via `head()` ai=27). Each iteration does an R2
  `.head()` and an HMAC `sign()`. `putBody` streams `req.body` into R2 with no size limit. There is no
  rate limiting anywhere.
- **Impact:** A single large-`n` claim request fans out to an unbounded number of R2 head + HMAC ops
  (CPU/subrequest exhaustion, wall-clock, cost). A large PUT (with a valid capability, or unauthenticated
  per COORD-2) fills R2 with junk under attacker-chosen keys. No cap on concurrent claims either.
- **Recommendation:** Reject bodies over a sane limit (claim: a few KB; put: the max legit block size,
  ~ a few hundred KB) by checking `Content-Length` up front and streaming with a byte ceiling. Cap
  `request.items.length` (e.g. ≤ 256) in `decodeClaimRequest`. Consider a per-token rate limit / CF rate
  limiting rule.

### [LOW] CBOR reader (cbor.ts) trusts attacker length fields; slice past end + wrong ai=27 handling
- **ID:** COORD-4
- **Location:** cloud/coordinator-cf/src/cbor.ts:12-36 (`head`), 48-61 (`readBytes`/`readText`)
- **Category:** wire-parsing/DoS
- **Confidence:** medium
- **Description:** `head()` for ai=25/26/27 reads past `buf` without a bounds check (indexes return
  `undefined` → `NaN`/garbage rather than throwing). `readBytes`/`readText` then `buf.slice(pos, pos+len)`
  with an unvalidated `len` (up to 2^53); `slice` clamps so it won't OOB-read, but a huge `len` combined
  with the item loop can be used with COORD-3. Also `head()` ai=27 does `Number(v)` on a full u64 — a body
  can supply a `len`/`kind` far outside the small enum the caller expects; the caller (`decodeClaimRequest`)
  only checks arity, not that `kind ∈ {TX,BLOCK}` (that is deferred to `bodyStoreKeyForClaim`, which is
  fine, but `id` length is also unchecked here — see the 32-byte check at worker.ts:181).
- **Impact:** Malformed claim CBOR produces confusing errors / NaN math rather than a clean 400; a
  contributing factor to COORD-3 amplification. Not a memory-safety issue in JS.
- **Recommendation:** Bounds-check `this.pos` against `buf.length` in `head()` before each multi-byte read
  and throw a clean "truncated". Reject `len` beyond a small max in `readBytes`/`readText`.

### [LOW] BloomDO /add unhex throws on odd/invalid hex (unhandled) and trusts caller network
- **ID:** COORD-5
- **Location:** cloud/coordinator-cf/src/bloom-do.ts:18 (`unhex` with `s.match(/../g)!`), 44-51 (`/add`)
- **Category:** error-handling
- **Confidence:** low
- **Description:** `unhex(s)` does `s.match(/../g)!.map(...)` — on an empty or odd-length string
  `s.match(/../g)` is `null` and the non-null assertion throws a TypeError, unhandled inside the DO fetch.
  The `/add` handler reads `{network, ids}` from JSON with no validation of shape/length. This path is
  internal (only `notifyBloom` calls it, with `parseBodyStoreKey`-validated 64-hex ids), so it is not
  directly reachable by an attacker today — but the DO trusts its caller and would fault on a malformed
  internal call.
- **Impact:** A malformed internal `/add` (or a future caller) faults the bloom update; low, given the
  current single trusted caller.
- **Recommendation:** Validate `ids` are 64-hex strings and `network` matches the guard before use; make
  `unhex` return empty / skip on a non-even-hex input rather than assert.

### [MEDIUM] SQL builders interpolate `pair` with no in-builder guard (defense-in-depth gap)
- **ID:** API-1
- **Current status (2026-07-05):** **FIXED/SUPERSEDED** by in-builder pair validation and
  `sentry-api-cf/test/panels.test.ts`.
- **Location:** cloud/sentry-api-cf/src/panels.ts:272 (`dexOrderbookFillsSql` — `pairClause = \` AND pair = '${pair}'\``), 296 (`dexOhlcSql` — `WHERE pair = '${pair}'`)
- **Category:** injection
- **Confidence:** high (that the guard is only at the callsite), low (that it is currently exploitable)
- **Description:** Unlike `dexTradesSql`/`dexSwapWhereClause` (which route `pair` through
  `validateDexPair`), `dexOrderbookFillsSql` and `dexOhlcSql` interpolate the raw `pair` argument directly
  into ClickHouse SQL with **no validation inside the builder**. Injection safety depends entirely on the
  single REST caller validating `pair` with `/^[0-9a-f.|]+$/` first (rest.ts:201 and :216). That is
  currently true, so it is not an active injection — but it is a fragile, inconsistent pattern: any new
  caller (e.g. a future streaming-hub panel, or a refactor) that forgets the callsite regex gets a raw
  ClickHouse injection. `mempoolSql`/`fetchPanels` do not call these two, so the guard lives in exactly one
  place per builder.
- **Impact:** Latent ClickHouse injection if a caller is ever added/changed without re-adding the callsite
  regex. Given `sentry_ro` is read-only, worst case is data exfiltration across tables / expensive queries,
  not writes — but that is still a real breach of the read scope.
- **Recommendation:** Make every builder self-guarding: call `validateDexPair(pair)` inside
  `dexOrderbookFillsSql` and `dexOhlcSql` (as `dexSwapWhereClause` already does), so injection safety does
  not depend on the caller. Same principle for `net`/`dex` (those already validate in-builder via
  `netClause`/`dexClause` — good; match that everywhere).

### [MEDIUM] `Access-Control-Allow-Origin: *` on every REST response, incl. authenticated ingest errors
- **ID:** API-2
- **Current status (2026-07-05):** **FIXED/SUPERSEDED** for write routes by scoped CORS and
  `sentry-api-cf/test/write-route-cors.test.ts`; public GET routes intentionally remain wildcard.
- **Location:** cloud/sentry-api-cf/src/rest.ts:61-65 (`CORS`), 358-368 (`json` merges `...CORS`), 260-263/291-294 (block/tx-detail hardcode `*`); worker.ts:68 (OPTIONS → `CORS`)
- **Category:** auth/trust-boundary
- **Confidence:** medium
- **Description:** The public read API sets `access-control-allow-origin: *` with
  `access-control-allow-methods: GET, POST, OPTIONS` and allows the `authorization` header. The data is
  intentionally public read-only, so `*` on GET is acceptable. The concern is that the same wildcard
  CORS + `POST` + `authorization` is advertised for the origin that also hosts the **write** ingest
  endpoints (`/v1/stream/ingest`, `/v1/stream/pending-order`). CORS does not itself authenticate (those
  routes are bearer-gated, API-good), but advertising `Allow-Origin: *` with `Allow-Headers: authorization`
  invites any web origin to attempt credentialed cross-site calls and normalizes a permissive posture on a
  worker that has a write surface. Note the MCP endpoint (mcp.ts) is correctly stricter (origin allowlist),
  so the posture is inconsistent within the same worker.
- **Impact:** Low direct impact (writes still need the bearer, which a browser attacker can't obtain), but
  it weakens defense-in-depth and means any site can drive the public API / burn ClickHouse budget on a
  victim's behalf. If a browser-accessible credential is ever introduced, `*` + `authorization` becomes an
  active CSRF/credential-leak vector.
- **Recommendation:** Scope the write endpoints' CORS to the known observatory origins (as MCP does), or
  drop `authorization` from `Allow-Headers` on the wildcard GET responses. Keep `*` only for the genuinely
  public GET analytics.

### [LOW] script_registry INSERT built by string concat from decoded (attacker-influenced) values
- **ID:** API-3
- **Location:** cloud/sentry-api-cf/src/worker.ts:224-231 (`populateScriptRegistry` VALUES concat), 175-232
- **Category:** injection
- **Confidence:** medium
- **Description:** The cron writes to `sentry.script_registry` as the write user by string-building
  `('${s.network}','${s.hash}','${s.type}',now())`. `network` is from a hardcoded list and `hash` comes
  from `blake2b` hex, so both are safe. But `s.type` is `script.type` from the decoder
  (`decodeTxDetail(...).scripts[].type`), and it is interpolated **unescaped**. Today `readScripts` only
  ever passes literals `"native"`/`"plutus_v1|2|3"` (block-contents.ts:510-513), so it is not currently
  attacker-controlled. However the value ultimately derives from decoding a body pulled from R2 — which,
  per COORD-1, can be attacker-poisoned — so the safety here rests on the decoder never surfacing a
  `type` string that isn't a hardcoded constant. This is a fragile invariant for a **write-path** INSERT.
- **Impact:** No injection today. If the decoder ever derives `type` from body bytes, this becomes a
  write-user ClickHouse injection reachable via a poisoned R2 body (chains off COORD-1). Write user
  (`sentry_anchor`) has INSERT grants, so the blast radius is larger than the read path.
- **Recommendation:** Validate/whitelist `s.type` against the known enum before the INSERT, or use
  parameterized ClickHouse insert (JSONEachRow via the HTTP body) instead of concatenated VALUES. Never
  string-concat a decoder-derived value into a write statement.

### [LOW] Recursive CBOR walker has no depth limit on block bodies fetched from R2
- **ID:** API-4
- **Location:** cloud/sentry-api-cf/src/block-contents.ts:76-104 (`skip` recursion), 158-207 (`readValue`/`readOutput` recursion), 372/468 (`decodeBlockContents`/`decodeTxDetail`)
- **Category:** wire-parsing/DoS
- **Confidence:** medium
- **Description:** `Reader.skip()` and the value/output readers recurse into nested arrays/maps/tags with
  **no depth cap**; indefinite-length items loop `while (this.p < this.b.length)`. The input is a block
  body fetched from the coordinator/R2 — per COORD-1 that body is not integrity-checked, so a poisoned
  object can be a deeply-nested or pathologically-structured CBOR blob. `tx` index is capped at 100000
  (rest.ts:283) and token/script lists are capped (block-contents.ts:175/228/337), but the structural
  recursion of `skip()` is not, so a body crafted with ~thousands of nested arrays can blow the JS call
  stack (RangeError) or run quadratically. It's wrapped in try/catch for a graceful response, and Workers
  cap CPU, so this is a robustness/DoS-amplification concern rather than RCE.
- **Impact:** A poisoned/oversized body can make `/v1/block-contents` and `/v1/tx-detail` throw or burn CPU
  per request; results are edge-cached so the amplification is bounded, but distinct hashes bypass the
  cache. Depends on COORD-1 to place hostile bytes.
- **Recommendation:** Add a recursion-depth counter (throw past ~64) and a total-element/iteration budget in
  `Reader`. Reject bodies larger than the max legit block size before decoding.

### [INFO] SSRF surface is constrained but worth noting: enricher fetches by request-derived hash
- **ID:** API-5
- **Location:** cloud/sentry-api-cf/src/rest.ts:249/284 (`fetch(\`${COORDINATOR_URL}/v1/bodies/${network}/block/${hash}\`)`), worker.ts:201; clickhouse.ts:26-42 / telegram worker.ts:161
- **Category:** other (SSRF)
- **Confidence:** high (that it is safe as written)
- **Description:** All outbound `fetch()` targets are fixed hosts: `COORDINATOR_URL` is a constant
  (`https://coordinator.kalxas.com`), `CLICKHOUSE_URL` is an env var (not request-derived), Telegram is a
  fixed host. The only request-derived pieces put into a URL are `network` (validated
  `/^[a-z0-9_]{1,32}$/` via `validateBodyNetwork`) and `hash` (validated `/^[0-9a-f]{64}$/`) — both are
  path segments on the fixed origin and cannot redirect the host. So there is **no** open SSRF. Noting it
  because it was in scope and the pattern (interpolating request input into a fetch URL) is one to keep an
  eye on if `COORDINATOR_URL`/`CLICKHOUSE_URL` ever become configurable per-request.
- **Impact:** None currently.
- **Recommendation:** Keep the host constant/env-only; never let a request choose the fetch origin. Consider
  URL-encoding the path segments even though the regexes already exclude `/`.

### [INFO] MCP `kalxas_api_get` path allowlist + origin gate look sound; note the fallback + wildcard-no-Origin
- **ID:** API-6
- **Location:** cloud/sentry-api-cf/src/mcp.ts:429-445 (`buildApiGetPath`/`isAllowedRestGetPath`), 598-611 (origin gate)
- **Category:** auth/trust-boundary
- **Confidence:** medium
- **Description:** `kalxas_api_get` correctly resolves the path against a fixed origin and rejects anything
  not in `EXACT_REST_GET_PATHS` or the two 64-hex templated routes, and explicitly blocks `/v1/stream*`.
  All tool inputs are zod-regex-constrained mirroring the REST guards. The origin gate returns `"*"` when
  **no** `Origin` header is present (mcp.ts:600) — i.e. non-browser clients (curl, other servers) are
  allowed with `Allow-Origin: *`, while browsers are held to the allowlist. That is the intended posture
  for a public read-only MCP, but it means the origin allowlist is only a browser control, not an auth
  boundary — anyone can call the MCP tools server-side. Since the tools are strictly the read-only public
  API surface, that's acceptable, but it should be a conscious decision (the MCP has no bearer). The
  `useSdkFallback` module-level `let` (mcp.ts:100) is a benign one-way latch, not a security issue.
- **Impact:** MCP is effectively public+read-only to any non-browser caller — matches intent, no write
  reachability found.
- **Recommendation:** Document that the MCP is intentionally unauthenticated public-read; if that ever
  changes, add a bearer rather than relying on the Origin gate.

### [INFO] `/v1/blocks/<hash>` and `/v1/tx/<hash>` are regex-pinned to 64-hex before interpolation — OK
- **ID:** API-7
- **Location:** cloud/sentry-api-cf/src/rest.ts:302-329
- **Category:** injection
- **Confidence:** high
- **Description:** These two routes interpolate `hash`/`tx[1]` straight into ClickHouse
  (`WHERE block_hash = '${hash}'`, `has(tx_ids, '${tx[1]}')`, `JSONExtractString(payload,'block_hash')='${hash}'`),
  but the capturing regexes (`/^\/v1\/blocks\/([0-9a-f]{64})$/`, `/^\/v1\/tx\/([0-9a-f]{64})$/`) constrain
  the value to exactly 64 lowercase hex chars, so no quote/`;`/comment can reach the query. Safe as written.
- **Impact:** None.
- **Recommendation:** No action; keep the anchored regex. (Same good pattern as `validateNetwork`.)

---

## Notes / things that looked OK

- **ClickHouse read-user injection guards are mostly solid.** `validateNetwork`/`validateDex`/
  `validateDexPair`/`clampMinutes` are anchored regexes / bounded integers applied *inside* the builders
  for `network`/`dex`, and `limit`/`interval`/`minutes` are clamped to integers. The only in-builder gaps
  are `pair` in two builders (API-1). CNT `policy`/`name` are 56-hex / hex validated at the callsite
  (rest.ts:227). The read user is `sentry_ro` (readonly), which bounds injection blast radius.
- **Constant-time compares present:** coordinator `safeEqual` (SHA-256 digest XOR) and sentry-api
  `authMatches` (full-scan XOR incl. length) both avoid early-exit timing oracles. `authMatches` correctly
  fails closed when the token is unset — the coordinator's `if (env.AUTH_TOKEN)` guards do NOT (COORD-2).
- **R2 key construction is well-constrained** (worker.ts:170-202): `validNetwork`
  (`/^[a-z0-9_]+$/`), `validKind` (`tx|block` enum), `validIdHex` (`/^[0-9a-f]{64}$/`), rejects extra path
  segments and rebuilds the canonical `raw/<net>/<kind>/<idhex>` — no traversal reachable. The claim path
  additionally enforces `id.length === 32`. Path injection into R2 keys is not exploitable; the integrity
  gap is the *content* (COORD-1), not the key.
- **ChainModel** (chain-model.ts) has explicit cycle guards on both the spine walk and `collectSubtree`,
  so an adversarial prev-hash DAG (e.g. via the ingest push) cannot loop forever. Push events are structurally
  validated (`isChainBlockRow`, `isPendingOrderEvent`) and bearer-gated before reaching the DO.
- **bech32/blake2b/asset-label** are pure and defensive (encode-only bech32, best-effort address render,
  fallbacks on odd input); blake2b is a rule-10-relevant own-implementation but it's non-consensus display
  hashing only and is test-vector-checked per its header comment.
- **The ChainHubDO ingest bearer** (`STREAM_INGEST_TOKEN`) is the only public-API write path and is
  correctly closed-by-default + constant-time + network-validated-before-DO-id (worker.ts:73-99).
- Query timeouts are enforced client-side (`AbortSignal.timeout`) on both read and write ClickHouse calls,
  so a hung query can't wedge the stream loop.
