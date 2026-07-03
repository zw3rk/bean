---
type: Report
title: "INFRA findings"
---

# INFRA findings

Scope: the fly.io relay + sentry deployment infra. I read every file under `cloud/relay-fly/`
(`entrypoint.sh`, `entrypoint-leios.sh`, `Dockerfile`, `fly.toml`, `scale.sh`, `mem.sh`, `README.md`,
`.dockerignore`, `.gitignore`) and `cloud/sentry-fly/` (`entrypoint.sh`, `Dockerfile`, `fly.toml`,
`scale.sh`, `mem.sh`, `README.md`, `.dockerignore`, `.gitignore`), plus the copied-in Gradle launcher
`cloud/relay-fly/node-app/bin/node-app` to confirm how `JAVA_OPTS`/`SENTRY_AGENT_OPTS` reach the JVM
command line. Java source (RelayMain/relay-auth verification) is out of scope; I only note where infra
depends on it.

---

### [MEDIUM] Coordinator/collector bearer tokens are placed on the JVM command line (visible in process argv)
- **ID:** INFRA-1
- **Location:** `cloud/sentry-fly/entrypoint.sh:86-97` (builds `SENTRY_AGENT_OPTS` with
  `-Dsentry.coordinator.token=${SENTRY_COORDINATOR_TOKEN:-}` and
  `-Dsentry.collector.token=${SENTRY_COLLECTOR_TOKEN}`); consumed by
  `cloud/relay-fly/node-app/bin/node-app:205,244-260` (the same Gradle launcher shape the sentry-agent
  bundle uses: `eval "set -- $(printf '%s\n' "$DEFAULT_JVM_OPTS $JAVA_OPTS $NODE_APP_OPTS" | …)"` then
  `exec "$JAVACMD" "$@"`).
- **Category:** auth/trust-boundary
- **Confidence:** high
- **Description:** The coordinator and collector tokens are correctly kept out of `fly.toml` and injected
  via `fly secrets` (good). But `entrypoint.sh` folds them into `SENTRY_AGENT_OPTS` as `-D` system
  properties, and the Gradle launcher expands that opts string into the `java` process's `argv`
  (`exec "$JAVACMD" "$@"`). System properties passed on the command line are world-readable via
  `/proc/<pid>/cmdline` and `ps -ef` to any process/user sharing the machine, and they routinely leak
  into crash dumps, `jcmd VM.command_line`, `jcmd VM.system_properties`, and process listings. The repo
  even documents SSHing into the box (`fly ssh console -C …`) and running `jattach`/`jcmd` for memory
  diagnostics, all of which can surface the argv.
- **Impact:** A bearer token that authorizes uploads to the Cloudflare coordinator (body claim/upload)
  and event ingest to `intel.kalxas.com` can be read by any co-tenant process or anyone with a shell on
  the microVM, or captured in a diagnostic dump — defeating the point of storing it as a `fly secret`.
- **Recommendation:** Keep the tokens as environment variables (they already are — `SENTRY_COORDINATOR_TOKEN`
  / `SENTRY_COLLECTOR_TOKEN`) and have the agent read them from the environment (or from a file passed by
  path), rather than reflecting them into `-D` sysprops on the command line. If they must be Java
  properties, write them into the `/data/sentry.properties` file that is already passed as the sole
  argument (file perms 600), not onto argv. At minimum, do not echo/derive them into any startup banner.

### [LOW] Containers run as root (no `USER` directive)
- **ID:** INFRA-2
- **Location:** `cloud/relay-fly/Dockerfile:9-31` and `cloud/sentry-fly/Dockerfile:7-23` — neither adds a
  `USER`, so `entrypoint.sh`/`entrypoint-leios.sh` and the JVM run as UID 0.
- **Category:** auth/trust-boundary
- **Confidence:** high
- **Description:** Both images run the network-facing JVM as root. The relay/sentry parse untrusted N2N
  CBOR from arbitrary internet peers on public ports (3000-3003, 4001, 4002); a memory-safety or
  deserialization bug reached from the network would execute with root inside the container. There is no
  reason the fan-out relay or the capture agent needs UID 0 — they only bind ports >1023 (well, 3000 is
  >1023 too) and write to `/data`.
- **Impact:** Larger blast radius for any RCE/escape from the JVM: root-in-container weakens the
  microVM's defense-in-depth and makes a container-escape primitive more useful. Also lets a compromised
  process rewrite the entrypoints/binary in the (ephemeral) fs.
- **Recommendation:** Add a non-root user in the Dockerfile (`RUN useradd -r -u 10001 bean && chown -R
  bean /data /opt/...`) and `USER bean`. `/data` is created and owned appropriately; ports are all
  non-privileged. Verify fly's init tolerates a non-root entrypoint (it does).

### [LOW] Base image pinned only by mutable tag, not by digest (supply-chain)
- **ID:** INFRA-3
- **Location:** `cloud/relay-fly/Dockerfile:9` and `cloud/sentry-fly/Dockerfile:7` — `FROM
  eclipse-temurin:25-jre`; plus `apt-get install -y --no-install-recommends libjemalloc2` at
  `cloud/relay-fly/Dockerfile:15-17` / `cloud/sentry-fly/Dockerfile:13-15` with no version pin.
- **Category:** other (supply-chain)
- **Confidence:** high
- **Description:** `eclipse-temurin:25-jre` is a floating tag; whatever the remote fly builder pulls at
  deploy time is trusted implicitly. Same for the unpinned `libjemalloc2` apt package. There is no
  digest pin (`@sha256:…`) and no lockfile, so two deploys can silently produce different base layers,
  and a compromised/repointed upstream tag would flow straight into a network-facing node.
- **Impact:** Non-reproducible builds and an unverified supply-chain root of trust for a
  consensus-adjacent, internet-exposed process. Lower severity because the payload (`node-app`/
  `sentry-agent`) is built from the repo, but the JRE and jemalloc are still fully trusted.
- **Recommendation:** Pin the base by digest (`FROM eclipse-temurin:25-jre@sha256:…`) and update it
  deliberately. Consider pinning the apt package version, or drop the apt step and rely on the documented
  glibc `MALLOC_ARENA_MAX=1` fallback if reproducibility matters more than jemalloc's decay behavior.

### [LOW] Upstream-listen (producer dial-in) ports 4001/4002 are exposed as fully public anycast services
- **ID:** INFRA-4
- **Location:** `cloud/relay-fly/fly.toml:137-157` (the `4001`/`4002` `[[services]]` with a public
  `[[services.ports]]`, no `handlers`, on the same anycast IP as the fan-out). Auth is delegated entirely
  to the app-layer `--pool-cold-vkey` relay-auth check (`fly.toml:29,54,68`; verification lives in the
  Java `RelayMain`/relay-auth code, out of scope).
- **Category:** auth/trust-boundary
- **Confidence:** medium
- **Description:** The port the NAT'd producer dials in on is published as an ordinary public fly service
  reachable by anyone on the internet (the anycast IPv4). Its only gate is the application-layer relay-auth
  handshake keyed on the pool cold **vkey** (public material). This is by design (the producer is NAT'd
  and must be able to dial in from anywhere), so it is not a misconfiguration per se — but it does mean an
  attacker can reach the dial-in listener directly and hammer the relay-auth path (connection floods,
  malformed handshakes, auth-bypass attempts). The intended narrowness ("only the darwin-2 producer") is
  not enforced at the network layer at all. Note the `4003` slot is correctly unused (leios is dial-mode),
  so there is no accidental extra exposure there.
- **Impact:** The dial-in surface is as broad as the public fan-out; the entire trust of the
  producer<->relay link rests on the app-layer cert check being correct and DoS-resistant. A weakness in
  relay-auth (spoof/replay/resource-exhaustion) is directly internet-reachable.
- **Recommendation:** If the producer's source address is stable, restrict 4001/4002 with a fly firewall /
  allow-list (or move the dial-in onto the fly 6PN / WireGuard mesh) so the public internet cannot reach
  the upstream-listen listener at all. Otherwise ensure relay-auth is rate-limited and hardened against
  unauthenticated connection floods, and document that these ports rely solely on app-layer auth.

### [LOW] Sentry accepts public inbound TxSubmission2 on mainnet :3000 with an advertised, DNS-registered IP
- **ID:** INFRA-5
- **Location:** `cloud/sentry-fly/fly.toml:31-33,41-42,70-74` — `SENTRY_MAINNET_INBOUND_PORT = "3000"`,
  a public `[[services]]` on `internal_port = 3000`, and `SENTRY_ADVERTISE_V4 = "137.66.56.242"`
  advertised over PeerSharing; the comment states this IP joins the `relays.zw3rkpool.com:3000` DNS
  round-robin.
- **Category:** auth/trust-boundary
- **Confidence:** medium
- **Description:** The sentry opens an unauthenticated public inbound N2N listener on the mainnet port and
  advertises it into a *registered production relay* DNS record. Any mainnet peer can dial it and push
  arbitrary TxSubmission2 traffic, which the sentry parses (untrusted CBOR) and forwards to the
  coordinator/R2. Because the IP is in the ZW3RK pool's relay round-robin, real mainnet peers will treat
  it as a bona-fide relay, so it carries real load and is a named target. There is no inbound rate limit /
  authz visible in the infra config; DoS resistance depends on the agent internals (out of scope).
- **Impact:** A public, discoverable, unauthenticated mainnet ingestion point sharing identity with a
  production pool relay. An attacker who can crash or OOM the sentry (or flood R2 uploads / coordinator
  claims) affects both mempool capture and the pool's relay DNS health. Also concentrates untrusted-CBOR
  attack surface on the smallest (256 MB) VM tier.
- **Recommendation:** Confirm the agent enforces inbound connection/tx rate limits and body-size caps
  before this IP is in a production relay round-robin; consider separating the capture IP from the
  registered relay DNS so a capture-side DoS cannot degrade the pool's relay availability. Document the
  intended inbound protection posture in the sentry README.

### [INFO] Leios relay entrypoint grants broad native access despite the "crypto-free / no native deps" framing
- **ID:** INFRA-6
- **Location:** `cloud/relay-fly/entrypoint-leios.sh:51-55` — `JVM` includes
  `--enable-native-access=ALL-UNNAMED`; contrast `entrypoint.sh` (light relay) which does not, and the
  Dockerfile/README both describe the relay image as needing "no native libs / no native deps".
- **Category:** other
- **Confidence:** high
- **Description:** The leios follower entrypoint opens native access to all unnamed modules (the comment
  attributes it to the storage layer's mmap'd FFM reads). This is broader than necessary and slightly at
  odds with the "crypto-free, plain JRE, no native deps" claim used to justify the image. It is a
  hardening/consistency note, not an exploitable bug: the grant only matters if the process is already
  running attacker-controlled code, and it is a JVM warning-suppression flag, not a capability an external
  peer can invoke.
- **Impact:** Minimal. Weakens the "no FFM in the relay" invariant that the light-relay path relies on and
  loosens JDK's native-access guardrails for the whole classpath.
- **Recommendation:** If the leios follower's storage does use FFM, scope the grant to the specific module
  that needs it rather than `ALL-UNNAMED`, and update the README/Dockerfile comments so the "no native
  deps" statement is accurate for the leios group (it loads FFM for mmap even if not crypto). If it does
  not actually need it in relay-only mode, drop the flag.

### [INFO] Sentry env-var opts are string-concatenated and later word-split by the launcher (operator-controlled)
- **ID:** INFRA-7
- **Location:** `cloud/sentry-fly/entrypoint.sh:22-47` (`NET_OPTS` built by string append per network),
  `:86-97` (`SENTRY_AGENT_OPTS` interpolates `${NET_OPTS}` and raw env values unquoted); the launcher
  `cloud/relay-fly/node-app/bin/node-app:244-260` then word-splits the whole opts string via `xargs -n1`.
- **Category:** injection
- **Confidence:** low
- **Description:** Per-network values (`SENTRY_<NET>_PEERS`, `_MAGIC`, `_TARGET_PEERS`, `_INBOUND_PORT`)
  and the token/URL values are concatenated into one opts string that is subsequently re-split on
  whitespace and eval'd by the Gradle launcher's `set --` expansion. Values containing spaces, quotes, or
  shell metacharacters would be mis-tokenized (the launcher even documents it "will break if any of these
  variables contains a newline or an unmatched quote"). All inputs here are operator-set in `fly.toml` /
  `fly secrets`, not attacker-controlled, so this is a robustness/footgun note rather than an injection
  vector. The relay `entrypoint.sh` avoids this correctly by building `--net` specs with POSIX `set --`
  positional params (one un-split token each).
- **Impact:** A mis-set env value (e.g. a token with an unusual character, or a peer list with a stray
  space) could silently split into extra JVM args or truncate a value, causing a confusing startup
  failure — not a security breach.
- **Recommendation:** Prefer the `set --`/positional-param pattern already used in the relay entrypoint,
  or pass config through the `/data/sentry.properties` file rather than argv, so values are never
  re-word-split. Low priority given the trust model.

---

## Notes / things that looked OK

- **No key material in git or the build context.** `node-app/` and `sentry-agent/` are gitignored
  (build artifacts, copied at deploy time). Dockerfiles use explicit `COPY node-app /opt/node-app` /
  `COPY sentry-agent /opt/sentry-agent` (not `COPY . .`), so only named artifacts land in the image; no
  `.skey`/`cert`/`keys/` files exist in either build-context directory. The `relay-auth.skey`/`.cert`
  (producer-side secret) is referenced only in comments and lives on darwin-2, not in this infra.
- **Only PUBLIC key material is in `fly.toml`.** `PREVIEW/PREPROD_POOL_COLD_VKEY` is a pool cold
  *verify* key (public), correctly used only to auth-gate the dial-in. Documented as public
  (`fly.toml:28-29`) and matches `lode/runbooks/relay-fly-deploy.md`. No KES/opcert/VRF/cold-skey
  material anywhere in scope.
- **Leios hot-key reuse concern does not apply here.** Both leios entrypoints run in *relay/follow-only*
  mode with no `--vote-key/--pool-id/--committee-pool-ids`, so no hot keys (KES/opcert/VRF) are loaded
  or referenced at all — there is no accidental shared-hot-key path in the infra. (Whether a leios
  *producer* would correctly get its own hot keys is a keygen/ops concern outside these files.)
- **Secrets separation is otherwise correct:** coordinator/collector *tokens* via `fly secrets`, URLs
  (non-secret) in `fly.toml`. The only issue is INFRA-1 (tokens reflected onto argv).
- **Relay entrypoint shell hygiene is solid:** POSIX `#!/bin/sh`, `set -e`, `set --` positional-param
  arg assembly (no word-split hazard), `printenv` with safe fallbacks, per-network `mkdir -p`, explicit
  unset-var checks with clear errors. `scale.sh`/`mem.sh` use `set -euo pipefail`, quote expansions, and
  never auto-destroy machines (report duplicates for manual pruning).
- **No `wget`/`curl`/remote download** in any entrypoint or Dockerfile — no unverified supply-chain fetch
  at runtime (the only network pull is the apt base-image layer, INFRA-3).
- **`4003` upstream-listen slot correctly unused** (leios is dial-mode only), and the port map matches
  the documented topology (sentry inbound 300x, relay fan-out 300x, upstream-listen 400x). The
  `3003` "conflict" with `scripts/oracle.sh` is cross-machine (per-microVM `internal_port`), not a real
  clash.
- **`proxy_proto` handler / `<NET>_PROXY_PROTO` are correctly kept in lock-step** and deliberately NOT
  enabled on the leios fan-out (would corrupt the mux until the accept-side reader lands) nor on the
  upstream-listen ports — the comments document the invariant clearly.
- **`-XX:+ExitOnOutOfMemoryError` + fly restart** and `body-store=disk` bound the heap; resource limits
  are set (`[[vm]] memory`, `-Xmx`, capped metaspace/code-cache/direct-memory). Disk is ephemeral and
  documented as re-synced; no unbounded paid volume.
