---
type: Plan
title: "Kalxas HA / standby + R2-restore drill — Box A/B availability & disaster recovery"
status: proposed
created: 2026-07-04
---

# Kalxas HA / standby + R2-restore drill

**Follow-up from:** [2026-07-03-kalxas-platform-state-of-the-union.md](../reports/2026-07-03-kalxas-platform-state-of-the-union.md)
risk register #4 ("both Hetzner boxes are single machines with no HA; ClickHouse has no replica") and
recommendation #13. This is the availability/DR workstream the cost/abuse PRD
([kalxas-ddos-cost-latency-protection-prd.md](kalxas-ddos-cost-latency-protection-prd.md)) explicitly
does **not** cover (its §6.2 mentions Hetzner traffic warnings but has no HA/failover acceptance
criterion).

> **One-line thesis.** The Kalxas intelligence value that is *not* re-derivable is the **raw
> per-sensor observation event stream** (`sentry.events` + `events.cbor.log` — the first-seen
> timestamps that power every diffusion/fork graph). Bodies already survive a box loss (R2), and every
> enriched dimension can be rebuilt from `bean-index` or by re-enriching R2 bodies. So DR is **not** a
> "replicate everything" problem — it is: (1) continuously protect the event stream off-box, (2) prove
> we can restore it and re-derive the rest, (3) decide how fast (RTO) the public observatory must come
> back. Start with a *drill*, not a standby.

---

## 1. Scope & non-goals

**In scope:** availability + disaster recovery for the two Hetzner boxes and the R2 body archive —
**Box A** (`intelligence` / `88.99.31.83`: ClickHouse + `sentry-ingest` + `sentry-enricher` +
`sentry-forktracker` + validators + Caddy) and **Box B** (`idx` / `159.69.57.53`: the 3 per-network
`bean-index` instances). The **R2 body archive** and **Cloudflare edge** are already effectively HA (CF
anycast + R2 multi-region) and are treated as *dependencies we restore from*, not things we protect.

**Non-goals:** the block-producing node and relay swarm (separate owner); the edge sentry fleet (already
N-region, stateless, self-restarting — a region loss is not a data-loss event); performance tuning;
security hardening (its own workstream in the SOTU report).

---

## 2. Current redundancy posture (grounded)

| Asset | Redundancy today | Off-box copy? | Verdict |
|---|---|---|---|
| Cloudflare Workers / R2 / KV / DO | CF anycast + R2 multi-region | n/a (is the durable store) | **HA** |
| Edge sentries (fly, 12 regions) | N regions, stateless, `Restart` | ephemeral spool only | **HA** (region loss ≠ data loss) |
| **Box A ClickHouse** (`sentry.events`, dims, DEX/CNT) | internal NVMe **RAID1 only** | **unverified** — runbooks *describe* "cold exports + nightly backups to R2" but no automated job confirmed (`bean-sentry-central-deploy.md:107,111`; central-deploy has no backup unit) | **SPOF** — sole analytics store **and** the public-API backend |
| **Box A `events.cbor.log` / `events.jsonl`** (the replay source) | RAID1 only, single box | **unverified** (same as above) | **SPOF for the crown-jewel event stream** |
| Box A `raw/` local buffer | ephemeral → R2 | yes (R2) | fine (buffer only) |
| **Box B `bean-index`** (index + projections) | SSD RAID1 (index) + single btrfs HDD (block store) | block store rebuildable from chain; **R2 holds bodies** | **degrades gracefully** — Box B down → dims go stale, Box A analytics keep running (`bean-sentry-indexer-box.md:76-78`) |
| Box B from-genesis DBs / RocksDB projections | single HDD, btrfs `scrub` (detect only) | rebuildable (from genesis / R2 / #73 checkpoint) | rebuildable, slow (mainnet from-genesis ≈ 1.5 h + fold) |

**Two facts drive the design:**
1. **The event stream is the only non-re-derivable dataset.** Everything downstream (below) can be
   rebuilt; the per-sensor first-seen observation timestamps cannot.
2. **The R2 backup that the runbooks assume may not actually be running.** The SOTU infra pass found
   "no separate off-box backup of ClickHouse noted beyond R2 cold exports." **Verifying/establishing
   this is task 0** — DR posture is currently *unknown*, not merely *weak*.

---

## 3. Re-derivability analysis (what a restore actually has to recover)

| ClickHouse table | Engine | Source of truth if lost | Re-derivable? |
|---|---|---|---|
| `events` | ReplacingMergeTree(`event_id`) | `events.cbor.log` on Box A **only** | **NO off-box** — this is the RPO target |
| `block_contents`, `tx_identity` | ReplacingMergeTree | re-enrich from **R2 bodies** (`sentry-enricher` replays) | **Yes** (from R2) |
| `metadata_anchor`, `pool_dim` | ReplacingMergeTree(`updated_at`) | `bean-index` anchor archive + hourly reconcile | **Yes** (Box B re-pushes) |
| `fork_events`, `fork_branch`, `tx_lost_fate` | ReplacingMergeTree | `forktracker` replay of `events.cbor.log` | Yes *iff* the event log survives |
| `tx_validation_result`, `block_validation_result`, `tx_double_spend` | ReplacingMergeTree | validators re-run over captured data | Yes (re-run) |
| `dex_*`, `cnt_asset` | Replacing/Summing | `bean-index` DEX/CNT adapters | Yes (Box B) |

**Conclusion:** protect `events` (via `events.cbor.log` **and/or** ClickHouse `events` partitions) off-box,
keep the R2 body archive intact, and keep `bean-index` rebuildable — and the entire warehouse can be
reconstructed. RPO is bounded by the *event-stream* backup cadence, not by a full-DB backup.

---

## 4. Failure modes & blast radius

- **Box A hardware loss / disk failure past RAID1** → observatory + **all** public analytics stall (the
  Worker's only backend is Box A ClickHouse); enrichment/validation stop. If the event log isn't off-box,
  **permanent loss of historical diffusion/fork timing**. *Highest-impact scenario.*
- **Box A ClickHouse corruption / bad merge / accidental `DROP`** → same blast radius, recoverable only
  from a backup (which may not exist). Argues for backups even before a second box.
- **Box B hardware loss** → enrichment dims (tickers, anchors, fork-winner, handles, DEX/CNT) go stale;
  core capture→ClickHouse→diffusion/fork analytics keep running. **Graceful** — rebuild Box B at leisure.
- **R2 loss** (Cloudflare-side, low probability) → lose the raw body archive; ids/events survive in
  ClickHouse; bodies un-re-fetchable (ephemeral at the edge). Out of our control; note as accepted risk.
- **vSwitch (VLAN 4000) down** → Box B anchor writes fail; the sink retains its batch + the hourly
  reconcile re-sends, so self-heals on link return (`ClickHouseAnchorSink`). Not a data-loss event.

---

## 5. Target objectives (to decide — see Open questions)

| Objective | Proposed starting target | Rationale |
|---|---|---|
| **RPO** (max data loss) for `events` | **≤ 5 min** | continuous/near-continuous event-log ship to R2 |
| **RPO** for derived tables | **re-derivable** (hours to rebuild) | no backup needed; rebuild from R2 + Box B |
| **RTO** for the public observatory | **≤ 4 h** (Phase 0) → **≤ 30 min** (Phase 2 standby) | Phase 0 = restore-onto-fresh-box; Phase 2 = warm standby |
| **RTO** for full enrichment (Box B dims) | **≤ 24 h** | rebuild `bean-index` (from-genesis or #73 checkpoint) |

---

## 6. Design options

### Option A — Backup + restore to R2 (Phase 0; do first)
Continuously ship the non-re-derivable data to R2 and script the restore. Lowest cost, no second box.
- **Event stream:** stream/rotate `events.cbor.log` to R2 (e.g. minute segments, content-addressed), **or**
  a periodic `clickhouse-backup` of the `sentry.events` partitions (or `INSERT INTO FUNCTION s3(...)` cold
  export) to R2. Prefer the cbor log ship — it is the smallest, append-only, and already the replay source.
- **Schema + config:** back up `config/sentry-clickhouse/schema.sql` (in-repo already), the Caddy/Nix host
  config (in `zw3rk/infra/ops`, already versioned), and the agenix secrets manifest.
- **Restore:** fresh Hetzner box → `colmena apply` → apply schema → replay `events.cbor.log` from R2 into
  `sentry.events` → run `sentry-enricher` over R2 bodies → point `bean-index` reconcile at the new CH.
- **Pro:** cheapest, closes the *data-loss* risk immediately. **Con:** RTO is provisioning + replay time
  (hours); observatory is down meanwhile.

### Option B — ClickHouse native replication (Phase 2, if RTO demands)
`ReplicatedMergeTree` + ClickHouse Keeper with a second box (could be Box B, which has spare cores/RAM, or
a new cheap box) holding a live replica. The Worker fails over its `CLICKHOUSE_URL` to the replica.
- **Pro:** near-zero RPO + minutes RTO. **Con:** operational weight (Keeper quorum, schema migration to
  `Replicated*`, memory contention if co-located on Box B), and it only protects ClickHouse — the event
  *ingest* path (`sentry-ingest`) still needs a failover target.

### Option C — Warm standby that re-derives (Phase 2 alternative)
A second box kept warm with ClickHouse + the sentry-ingest stack, fed the **same** edge event stream
(edge ships to both collectors, or the standby replays R2). Promote by flipping the Worker + edge
`SENTRY_COLLECTOR_URL`. Leans on the re-derivability analysis (§3) rather than block-level replication.
- **Pro:** also gives ingest HA; conceptually simple. **Con:** double the ingest compute; drift between
  the two ClickHouse instances unless carefully reconciled.

**Recommendation:** **Option A now** (it closes the actual data-loss risk and is a prerequisite for any
standby), measure the real RTO in the drill, then choose **B or C** only if the measured RTO exceeds the
target. Do not build a standby before a *proven* restore exists.

---

## 7. The R2-restore drill (the concrete follow-up deliverable)

A periodic game-day (quarterly, and after any schema change) that proves the restore path end-to-end on a
throwaway box — never against production.

**Procedure:**
1. Provision a scratch Hetzner box (or a local VM); `colmena apply` the `intelligence` profile.
2. Apply `config/sentry-clickhouse/schema.sql`.
3. Restore `sentry.events` from R2 (replay the shipped `events.cbor.log` segments, or restore the
   `clickhouse-backup`), for a bounded window (e.g. last 7 days).
4. Re-enrich: run `sentry-enricher` against the **production R2** bodies (read-only) → `block_contents`,
   `tx_identity`.
5. Re-derive dims: point a `bean-index` reconcile (or a JSONL load) at the scratch ClickHouse.
6. Bring up a scratch `bean-sentry-api` Worker (or `wrangler dev`) against the scratch ClickHouse.

**Acceptance predicate (the drill passes iff all hold):**
- Restored `sentry.events` row count for the window is within a small delta of production (dedup by
  `event_id` makes this exact for settled partitions).
- `queries.sql` diffusion + fork-detection queries return non-empty, matching-shape results.
- The observatory renders the live chain view + at least one fork + one diffusion panel from restored data.
- **Measured RTO and RPO are recorded** in a dated `lode/reports/` drill artifact; compare to §5 targets.

---

## 8. Phased plan

**Phase 0 — Establish + prove backup (no second box).**
- [ ] **Verify** whether any CH/event-log backup to R2 runs today (task 0 — posture is currently unknown).
- [ ] Implement continuous `events.cbor.log` → R2 ship (systemd timer or a sink) with a documented cadence.
- [ ] Script the restore (Option A) and check it into `scripts/` + a runbook.
- [ ] Run the first **R2-restore drill** (§7); record RTO/RPO.

**Phase 1 — Automate + monitor.**
- [ ] Quarterly drill on a schedule; alert if a backup segment is stale (ties into R10 observability).
- [ ] Document the Box B rebuild path (from-genesis vs #73 checkpoint) as a runbook with measured times.

**Phase 2 — Standby (only if measured RTO > target).**
- [ ] Choose Option B (ClickHouse replication) or C (warm re-deriving standby); implement failover of the
      Worker `CLICKHOUSE_URL` (+ edge `SENTRY_COLLECTOR_URL` for C).

---

## 9. Acceptance criteria (workstream done when)

- [ ] The non-re-derivable event stream is continuously backed up off-box (R2) with a known, monitored RPO.
- [ ] A scripted, documented restore exists and has passed the drill's acceptance predicate at least once.
- [ ] Measured RTO/RPO are recorded and either meet §5 targets or a standby (Phase 2) is scheduled.
- [ ] The Box B rebuild path is a runbook with measured times.
- [ ] The SOTU risk-register #4 is updated to reference this plan's state.

---

## 10. Open questions

- What RTO does the public observatory actually need — is hours-down acceptable (Phase 0 only), or is a
  warm standby required (Phase 2)?
- Ship `events.cbor.log` segments, or `clickhouse-backup` the `events` partitions — or both? (The cbor log
  is smaller and already the replay source; the backup is a faster restore.)
- Does a CH/event backup to R2 already run (verify before building anything)?
- Second box for replication: reuse Box B (spare capacity, but memory contention with the indexers) or a
  new cheap Hetzner box?
- What is the acceptable historical-timing loss on a total Box A loss if the event log is *not* yet shipped
  off-box (the interim risk until Phase 0 lands)?

---

## References
- [2026-07-03-kalxas-platform-state-of-the-union.md](../reports/2026-07-03-kalxas-platform-state-of-the-union.md) (risk #4, rec #13)
- [bean-sentry-central-deploy.md](../runbooks/bean-sentry-central-deploy.md) (Box A disk layout, R2 retention intent)
- [bean-sentry-indexer-box.md](../runbooks/bean-sentry-indexer-box.md) (Box B rebuildable-data model, graceful degradation)
- [bean-sentry-infrastructure.md](bean-sentry-infrastructure.md) §5, §9 (R2 archive + cold export design)
- `config/sentry-clickhouse/{schema.sql,queries.sql,load.sh}`; `sentry-enricher`, `sentry-forktracker`; `bean-index` anchor reconcile (`ClickHouseAnchorSink`).
