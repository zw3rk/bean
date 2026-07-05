---
type: Report
title: "/goal — Kalxas infra hardening completion (from #52 onward)"
date: 2026-07-04
---

# /goal — Kalxas infra hardening completion (from #52 onward)

> Paste this as the standing goal to drive the remaining Kalxas hardening. It is both a **handoff**
> (landing state) and a **directive** (how to work). The task list is the single source of truth for
> *what* is left; this doc is *how* to execute it.

## Mission

Bring **fork intelligence back up safely** (land #52 so `sentry-forktracker` can run with bounded output),
**durably close the disk-full class** (#53 retention), and then drive the remaining
[infra-hardening blueprint](../plan/kalxas-infra-hardening-blueprint.md) backlog (workstreams A–K) to green —
every production surface verified. Do not regress the two incidents already resolved this session.

## Working agreements (NON-NEGOTIABLE)

1. **Always drive from the todo list.** Every turn: `TaskList` → claim an *unblocked* task
   (`TaskUpdate` → `in_progress`, set owner) → do it → `TaskUpdate` → `completed` **only after its
   quality gate passes**. Never work off-list. Prefer lowest-ID unblocked task unless a dependency
   or the operator says otherwise.
2. **Add items as they come.** The moment you discover a bug, sub-task, follow-up, or **incident**,
   `TaskCreate` it immediately with a clear description + dependencies. (This session surfaced two
   incidents mid-work — forktracker OOM #51 and disk-full #53 — filed on sight.) Never carry a
   discovery only in your head.
3. **Map dependencies explicitly.** Wire `addBlockedBy`/`addBlocks` on every task so a subagent can
   pick ANY unblocked task and know it is safe to start in parallel. If a task must precede another,
   the edge must exist in the list, not just in prose.
4. **Parallelize with right-sized subagents.** Fan out independent tasks concurrently (one message,
   multiple `Agent` calls). Choose the model tier by complexity (below). Use `isolation: "worktree"`
   when agents mutate the same repo files in parallel; otherwise keep them on disjoint files. Relay
   only each agent's conclusion — never dump transcripts.
5. **Quality gate every step** (below) before marking done.
6. **Deploy discipline** (below): verify live after every deploy; never leave a production surface
   unverified.

## Subagent tiering (appropriate intelligence)

- **haiku / low** — mechanical, well-specified, low-risk: decision notes (A5), doc/runbook authoring
  (G2), simple config edits, grep/inventory sweeps, test-fixture updates, applying a known CF-dashboard
  recipe.
- **sonnet / medium** — scoped implementation + investigation: ClickHouse query-cost profiling (C2),
  grant/permission audits (A6), single-file worker changes, CF rate-limit/WAF rule authoring (B1/B2),
  Caddy-metrics + Prometheus wiring (H3/H4), K2/K3.
- **opus / high** — complex code, RCA, design, anything **security- or data-critical**: the #52
  forktracker windowing refactor, D3 content-address verification, the C1/#53 retention design,
  multi-file refactors (F2→F3 CSP), and ANY change touching destructive data ops, the ledger/UTxO/
  consensus, or a production `colmena`/ClickHouse mutation.
- **Default**: inherit the session model; override only when clearly warranted. When unsure, go
  **higher** for correctness-critical work, **lower** for mechanical work.

## Current state (2026-07-04)

**Repos / where work lands**
- App + workers + docs: `cardano-bean` (this worktree `…/zazzy-herding-nova`, branch
  `cardanoscan-compat-surface`). Deploy: `wrangler deploy` (nix `.#coordinator-cf` shell),
  `scripts/sentry-api-cf-deploy.sh`, `fly deploy -a bean-sentry-preview`, `make sentry-dist` + tar-swap
  for the JVM sentry-* bundles, `scripts/deploy-index.sh` for bean-index.
- Box config: external repo `~/Projects/zw3rk/infra/ops`, branch **`new-master`** (clean; ahead of
  origin, unpushed — do not push), deployed with **colmena** (`nix develop -c colmena apply --on
  <intelligence|idx>`). **Scope every kalxas change to the two host files only** (`hosts/x86_64-{intelligence,idx}.nix`)
  with `lib.mkForce`; **NEVER edit the shared `basics.nix`/`monitoring.nix`** (fleet-wide).

**Boxes** (both current on `new-master`; single-machine, **no HA**)
- **Box A `intelligence`** `88.99.31.83` / VLAN `10.0.40.1` — ClickHouse + sentry-ingest + enricher +
  forktracker + validators + caddy (`intel.kalxas.com`). Disk was **100% full** (RCA below); **now 41%
  / 277 G free**.
- **Box B `idx`** `159.69.57.53` / VLAN `10.0.40.2` — 3× bean-index + caddy (`{net}.idx.kalxas.com`,
  `*.kalxas.rest`).
- Cloudflare: workers `coordinator-cf` (`coordinator.kalxas.com`), `sentry-api-cf`
  (`sentry[-api].kalxas.com`) + R2/KV/DO. fly: `bean-sentry-preview` (12 regions; the `fly.toml` app
  name is deliberately kept as `bean-sentry-preview`; the dedicated IPs are load-bearing, so deploy with
  `-a bean-sentry-preview`).

**Done this session (all verified live)** — D1, D2 (coordinator); E2, E3, E4, E5, F1, B3, G1, E1
(observatory); I1 (fleet); **A2, A3** (infra: node-exporter→VLAN, closed iperf :5201). Two incidents
RCA'd + resolved: **#51** forktracker OOM (streaming replay+write), **#53** disk-full (truncated the
260 GiB `sentry.fork_branch`, added a 14-day TTL; disk 98%→41%).

**HARD CONSTRAINT — forktracker is intentionally DOWN.** `sentry-forktracker` on Box A is stopped and
pinned down via `systemd.services.sentry-forktracker.wantedBy = lib.mkForce []` (infra commit `07e2652`,
apply landing). The current build re-emits an unbounded ~3 GB `fork_branch.jsonl` per run → ch-load
re-inflates `sentry.fork_branch` to ~260 GB → fills Box A's disk. **Do NOT start forktracker until #52
lands.** Restoring it = task **#54** (blocked by #52).

**Other standing constraints:** ClickHouse has a 50 GB `max_table_size_to_drop` guard (use the
`/var/lib/clickhouse/flags/force_drop_table` flag for a deliberate large drop, then remove it). Both
boxes are single-machine — HA/replication is deferred (needs a new box;
[HA/DR plan](../plan/kalxas-ha-standby-r2-restore-drill.md)).

## The work + dependency graph

**Do #52 first** — it is the only currently-*degraded* capability (fork intelligence offline) and the
durable disk-recurrence fix. Then work the DAG. The blueprint
([kalxas-infra-hardening-blueprint.md](../plan/kalxas-infra-hardening-blueprint.md) §10/§11) is the
source of truth for each task's gate; the todo list holds live status + edges.

```
PRIORITY (opus): #52 forktracker windowed/bounded replay  ──▶  #54 restore forktracker (blocked by #52)
                     └─ also closes the #53 recurrence class (retention)

Ready NOW, fully parallel (pick tier in [brackets]):
  A5 ingest CF-tunnel note [haiku]      A6 CH grant audit [sonnet]     C2 CH query-cost profile [sonnet]
  D3 content-address verify [opus]      F2 extract inline scripts [sonnet] → F3 CSP [sonnet]
  H1 CF analytics/Logpush [operator]    H2 Hetzner traffic warnings [operator]
  H3 Prometheus on Box B [sonnet] (A2 done → unblocked) → H4 CH query-cost panel [sonnet]
  I2 real HMAC secret [operator]        I3 rotate/split tokens [operator] (D1 done)
  I4 fly rename + capture-IP split [operator]   K1 codify bean-index backend [sonnet]
  K2 deploy integrity gate [sonnet]     K3 SENTRY_COLLECTOR_URL drift [operator]
  J1 verify CH/event backup [sonnet] → J2 events.cbor.log→R2 [sonnet] → J3 restore drill [opus]
  B1 CF rate-limits: worker /v1+/mcp [operator/API] → (feeds) G2

Cloudflare-fronting chain (strict order; opus/operator):
  A4a CF DNS token → A4b Box B ACME DNS-01 → A4c orange-cloud *.idx/*.kalxas.rest → A4d firewall Box B→CF
       └─▶ B2 rate-limit+WAF Box B   └─▶ B4 edge-cache Box B

ClickHouse guards (strict order; sonnet then infra):
  C2 measure → C3 time-window unbounded panels → C1 add max_* limits + quota (dry-activate; verify no panel 5xx)
       └─▶ G2 kill-switch runbook (blocked by G1 done, B1, C1)

A1 /clickhouse CF-allowlist [opus] — real blast radius (a wrong CF range breaks the live observatory→
   ClickHouse path). Do carefully: draft → verify CF egress ranges → apply → probe (`/v1/networks`
   must stay 200) → rollback-ready.
D4 deploy preflight (blocked by D1 done) [sonnet].
```

## Quality gates

- **Repo code** (rule 0/9): write the failing test FIRST (red), implement (green), run the module's
  suite, confirm red-first by reverting the impl. Security fixes get a named regression test.
- **Infra (colmena)**: scope to the 2 kalxas hosts; `colmena apply dry-activate --on <host>` FIRST and
  read the blast radius (must be only the intended units) before `switch`; commit the infra change;
  `apply switch`; then a **live probe** (curl/ssh) proving the intended + no regression. A `colmena`
  non-zero exit caused only by the (intentionally-failed) forktracker unit is cosmetic — verify the
  actual change landed.
- **Every task's specific gate** is in the blueprint §11 row + the task description. Add a probe to
  `make verify-infra` (blueprint §12) where applicable.

## Deploy discipline

- Verify live after EVERY deploy (workers: `curl` the routes + `/v1/status` stamp; infra: probe the
  port/path; fly: `fly logs` heartbeat).
- **Never restart `sentry-forktracker` until #52** (see the hard constraint). Any `colmena apply` will
  try to auto-start it until the `wantedBy=[]` override is live — confirm it stays down after each apply
  and re-empty `fork_branch.jsonl` if it wrote one.
- Destructive ClickHouse ops: use the force-drop flag deliberately, restore the guard immediately after.
- Local commits are pre-authorized + frequent; **do not push or merge to master** (or push `new-master`)
  without an explicit ask.

## Definition of done

- #52 landed → forktracker restored (#54) producing **bounded** fork data; `sentry.fork_branch` stays
  small under the TTL; Box A disk healthy. Fork intelligence back online.
- Every blueprint task `completed` with its gate passed and a live probe recorded; `make verify-infra`
  green.
- No production surface left unverified; the two resolved incidents (#51, #53) do not recur.
- Deferred-with-a-reason items (HA/DR needs a new box; anything owner-gated) are explicitly parked in
  the list, not silently dropped.

## Pointers
- Blueprint (tasks + gates): [kalxas-infra-hardening-blueprint.md](../plan/kalxas-infra-hardening-blueprint.md)
- State-of-the-union (findings): [2026-07-03-kalxas-platform-state-of-the-union.md](../reports/2026-07-03-kalxas-platform-state-of-the-union.md)
- Cost/abuse PRD (target controls): [kalxas-ddos-cost-latency-protection-prd.md](../plan/kalxas-ddos-cost-latency-protection-prd.md)
- HA/DR follow-up: [kalxas-ha-standby-r2-restore-drill.md](../plan/kalxas-ha-standby-r2-restore-drill.md)
- Incident code: `sentry-event/.../CborEventLog.java`, `sentry-forktracker/.../ForkTracker.java`,
  `config/sentry-clickhouse/schema.sql` (fork_branch TTL).
