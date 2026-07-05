---
type: Report
title: "Kalxas hardening — completion hand-off (autonomous work done; operator-gated remainder)"
date: 2026-07-04
---

# Kalxas hardening — completion hand-off

Close-out of the `/goal` run ([2026-07-04-kalxas-hardening-goal.md](2026-07-04-kalxas-hardening-goal.md)).
Most repo-local/autonomously-doable blueprint tasks are landed, deployed, and verified; the remaining
items are either **operator-gated** on credentials I don't hold (CF write token, Hetzner Robot, secret
material, R2) or explicitly listed below as source-level follow-up. All code/infra commits are
**local (unpushed)** — you push/merge.

**2026-07-05 source refresh:** D3 is **not fully closed**. The enricher verifies body/key consistency
before emitting enriched rows, but current ClickHouse schema has no `hash_verified` field and public
`/v1/block-contents` / `/v1/tx-detail` still decode raw coordinator bytes without independently
checking the requested hash. Treat D3 as **D3a landed, D3b/D3c open** until verified-status
propagation and public refusal/labeling exist.

## Done + deployed + verified this run

**App / worker layer (Cloudflare, deployed live):** D1, D2 (coordinator fail-closed + bounds), E1–E5
(stream admission, SQL self-guards, error sanitize, timeouts, CORS), F1/F2/F3 (XSS: escape → no-inline
→ strict CSP, verified header live), B3 (cache-key + param reject), G1 (KV degrade flags), C2 (cost
profile), C3 (time-window panels — poolsSql 4.93 GB→~500 MB etc.), D4 (`cf-worker-preflight.sh`).

**ClickHouse / Box A (colmena, deployed):** A1 (`/clickhouse` CF-egress allowlist — direct non-CF probe
now 403, observatory still 200), A2 (node-exporter → VLAN-only), A3 (closed public :5201), C1
(`sentry_readonly` read/memory ceilings), H3 (Caddy metrics VLAN-only :9101), #58 (Prometheus server
loopback :9090 scraping all 3 targets UP + Grafana datasource), H4 (CH query-cost dashboard).

**Infra config / fleet:** K1 (bean-index per-network backend option), K2 (`deploy-index.sh` sha256 +
health-probe gate), I1 (fly tokens off argv), A5 (ingest-Tunnel decision: defer), A6 (CH grant audit),
G2 (kill-switch runbook), K3 (verified — no `SENTRY_COLLECTOR_URL` secret drift exists).

**Incidents RCA'd + resolved (all live-verified):**
- **#51/#52/#53** forktracker OOM + 260 GiB `fork_branch` disk-fill → bounded output (windowed replay +
  `block_hashes` cap=128), `fork_branch` now 50 MB, disk 43%, forktracker restored (#54). Fork
  intelligence back online (observatory `/v1/forks` + `/v1/fork-tree` 200 on all nets).
- **#56** `sentry-ch-load` had wedged **ALL** CH ingest (parallel-parse chunk artifact + `pipefail`
  aborting before `fork_branch`) → resilient per-table loader (a failure logs + holds, never aborts).
- **#59** `sentry-enricher` was OOM-crash-looping on the same 6 GB-log `readAllBytes` bug (block_contents
  stale ~7 days) → deployed streaming + incremental replay + 32-way parallel fetch; drained the backlog
  in ~5 min, `block_contents`/`tx_identity` fresh, no OOM.

## NEEDS YOU (operator-gated) — consolidated ask

1. **A scoped Cloudflare API token** (my current token is `account:read` only). With `Zone:DNS:Edit` +
   `Zone:Rulesets:Edit` (rate-limit/WAF) + `Account:Logpush/Analytics`, I can then do:
   - **A4a→b→c→d**: put Box B (`idx`) behind Cloudflare (DNS token → ACME DNS-01 → orange-cloud
     `*.idx`/`*.kalxas.rest` → firewall Box B :443 to CF ranges). Unblocks **B2** (WAF/rate-limit Box B)
     + **B4** (edge-cache Box B).
   - **B1**: CF rate-limit rules on the Worker `/v1` + `/mcp` (I can supply exact rule JSON).
   - **H1**: CF analytics + Logpush + notifications.
   Alternatively: do these in the CF dashboard and I'll provide the exact settings.
2. **Hetzner Robot access** (**H2**): traffic-limit warning thresholds on both boxes (Robot UI or API creds).
3. **Secret material**:
   - **I2**: a real sentry peer-HMAC secret (replace the default key id) — generate + distribute (agenix + fly).
   - **I3**: rotate + split the fleet tokens (coordinator/collector).
4. **An R2 bucket + write token** (**J2/J3**): for the `events.cbor.log → R2` backup (J1 confirmed NO
   off-box backup exists — `events.cbor.log`/`sentry.events` are RAID1-only). Then I build the continuous
   ship + first restore drill.
5. **I4 decision is no longer pending:** keep the current fly app name `bean-sentry-preview`. The name is
   cosmetically stale, but the dedicated IPs are load-bearing in relay DNS and fly has no in-place rename.
   Revisit only if product requirements justify a new-app/IP/DNS migration.

## Follow-ups filed (non-blocking)
- **#57** — root-cause the events.jsonl region the CH parser chokes on (ingest-side; loader is now
  resilient so it's not urgent).
- **#55** — CH grant defense-in-depth: PARKED (sentry_ro is already loopback+readonly+sentry-db-only, so
  A6-Fix2 is triple-neutered; Fix1 (passwordless `default` reachable over the /30 VLAN, used by idx) needs
  idx coordination). Analysis in the task.
- **#59 mechanism** — the enricher offset file (`.enricher-replay-offset`) persists on first-pass
  completion; the incremental delta-only passes + memory drop follow. Tested by the equivalence
  regression; watch that `block_contents` stays fresh.
- **D3b/D3c** — propagate verified/mismatch state out of the enricher and make public raw-body decode
  refuse or label mismatches. Enricher-only verification is not the same as coordinator verify-on-write.

## Verify / spot-checks
- `make verify-cf-workers` (D4) — coordinator auth + observatory stamp/CSP.
- **H4 dashboard** needs a UI spot-check: `ssh -L 3000:localhost:3000 root@88.99.31.83` → Grafana →
  Kalxas folder → "ClickHouse Query Cost" (all 4 panels load).
- Prometheus targets: `ssh root@88.99.31.83 'curl -s localhost:9090/api/v1/targets'` (3 UP).

## Landing state
- App/worker commits on branch `cardanoscan-compat-surface` (this worktree); infra commits on `new-master`
  in `~/Projects/zw3rk/infra` (git root — files under `ops/`). **All local, unpushed.**
- Cloudflare deploys are live (coordinator + sentry-api workers). Box A/B colmena applies are live.
- Memory: [[sentry-clickhouse-ingest-pipeline]] records the ingest pipeline + colmena gotchas.
