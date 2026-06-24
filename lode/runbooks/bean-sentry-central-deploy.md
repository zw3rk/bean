---
type: Runbook
title: "Runbook — bean-sentry central box (validator + ingest + enricher + fork-tracker + ClickHouse)"
---

# bean-sentry central box deployment

Standing up the whole central pipeline on **one Hetzner-auction box**. Reference target (what
this runbook is tuned for): **Xeon E3-1275v5 (4c/8t) · 64 GB ECC · 2×512 GB SSD · FSN1**. The
constraint is not capacity or speed — it is **sharing 4 cores + 64 GB between a validating bean
node and ClickHouse**, so partition deliberately. The lean architecture is
[bean-sentry-infrastructure.md §5](../plan/bean-sentry-infrastructure.md); the edge agent is
[bean-sentry-design.md](../plan/bean-sentry-design.md).

## 0. Decisions for this box

- **Start on Preview/Preprod, not mainnet.** The on-heap UTxO is small and catch-up is quick on
  4 cores; move to mainnet only once the box is proven and you have heap headroom.
- **Snapshot bootstrap is acceptable *here* — this validator only labels validity at the tip.** The
  project default is **sync from genesis** ([ADR-0018](../decisions/0018-genesis-sync-full-historical-validation.md));
  the Mithril Conway snapshot is a fast-bootstrap **fallback**, not the steady-state default. Box A's
  bean node is a *tip-following validity oracle* (accept/reject-at-tip, chain-selection) that needs
  only **current** ledger state, so the snapshot fast-path is fine for it. The **full historical
  record lives on the Box B indexer, which syncs from genesis** ([bean-sentry-indexer-box.md §0](bean-sentry-indexer-box.md)).
- **RAID1** the two SSDs (mirror, ~512 GB usable) — a data-collection box must survive a disk
  failure. Capacity is ample because **raw CBOR is archived to R2** (free egress), so the box
  keeps only the chain DB + ClickHouse hot data + the small JSONL/event logs locally.
- **TLS/mTLS terminates at caddy/nginx** in front; every JVM binds loopback.

## 1. Runtime dependencies — two classes

- **The sentry central services** (`sentry-ingest`, `sentry-enricher`, `sentry-forktracker`) are
  **pure JDK 25** — no native, no nix at runtime. Ship them as `installDist` distributions.
- **The validator** is the bean node (`node-app` `FullNodeMain`) and **needs `libsodium-vrf`** on
  the library path (CRY-1, VRF via FFM). Run it inside the nix dev shell (or install the
  `libsodium-vrf` fork and set the loader path) — it is the only piece with a native dep.

Build the service distributions (no nix needed to *run* them):

```bash
nix develop -c gradle :sentry-ingest:installDist :sentry-enricher:installDist \
                      :sentry-forktracker:installDist
# → each at <module>/build/install/<module>/bin/<module>
# Or all four at once, collected under build/sentry-dist/:
nix develop -c make sentry-dist
```

### NixOS deployment (infra/ops `x86_64-intelligence`)

The packaging **and** the NixOS module live in the **cardano-bean flake** (single source of truth,
versioned with the code): `packages.<system>.bean-sentry` (the four apps, pure JDK, **JRE bundled**
— so the importing host needs no JDK of its own) and `nixosModules.bean-sentry`. The host just adds
cardano-bean as a flake input and wires it in:

```nix
# flake inputs:  cardano-bean.url = "github:angerman/cardano-bean";
# host (x86_64-intelligence):
imports = [ inputs.cardano-bean.nixosModules.bean-sentry ];
services.bean-sentry = {
  package = inputs.cardano-bean.packages.${pkgs.system}.bean-sentry;
  ingest.enable = true; enricher.enable = true; forktracker.enable = true;
  # ONE agent unit per network (a single agent process speaks exactly one N2N network):
  agents.preview = { network = "preview"; peers = [ "preview-node.play.dev.cardano.org:3001" ]; };
  agents.leios   = { network = "leios"; magic = 164; peers = [ "leios-node.play.dev.cardano.org:3001" ]; };
};
```

> **JDK 25 is no longer an infra prerequisite.** The package bundles its own JRE 25
> (`wrapProgram --set-default JAVA_HOME`), built from cardano-bean's nixpkgs (which ships
> `temurin-bin-25`). The importing host's nixpkgs needs nothing — `jrePackage` is an optional
> override only. (`services.bean-sentry.jrePackage`, if set, must be ≥ 25; an assertion checks it.)

#### Packaging = FOD over a pre-built bundle (not gradle-in-nix)

`packages.bean-sentry` does **not** build gradle inside the nix sandbox — gradle can't TLS to the
plugin portal there to fetch its `kotlin-dsl` buildSrc plugin (verified: even the dev shell fails
offline on a fresh cache, so it's a portal download the sandbox blocks). Instead the bundle is built
where gradle works and fetched as a FOD:

1. **Build + publish** (CI does this on a `bean-sentry-<ver>` tag — `.github/workflows/bean-sentry-release.yml`):
   `nix develop -c make sentry-release` → `build/bean-sentry-dist-<ver>.tar.gz` (+ prints the SRI hash)
   → uploaded to a GitHub release. Verified end-to-end: the resulting nix package's launchers run
   with a fully clean env (bundled JRE, no dev shell).
2. **Consume**: `flake.nix` `packages.bean-sentry` `fetchurl`s that tarball and JRE-wraps it. Bump
   `version` + `hash` there per release (the values `make sentry-release` printed). The bundle is
   platform-independent — one tarball serves every system; each wraps its own JDK.

## 2. Resource budget (64 GB · 4c/8t)

| Service | Heap / memory | Notes |
|---|---|---|
| Validator (bean node) | `-Xmx8g` (Preview/Preprod) → `~16–24g` (mainnet) | on-heap UTxO; size to the network |
| ClickHouse | `max_server_memory_usage ≈ 24G` (Preview) → trim for mainnet | cap it so it can't starve the validator |
| ingest / enricher / fork-tracker | ~1 GB heap each (defaults fine) | tiny |
| OS + page cache | leave ~16–20 GB free | the page cache makes the SSD reads fly for both DBs |

CPU: the only contention is **validator catch-up** (parallel witness verify) vs **ClickHouse
merges**. It is a one-time cost; expect catch-up to be slower than a 6-core box. Steady-state
(one block per ~20 s) is trivial.

## 3. Disk layout (≈512 GB usable)

```
/srv/sentry/ingest/        raw/ (small local buffer → R2), events.jsonl, events.cbor.log
/srv/sentry/enriched/      block_contents.jsonl, tx_identity.jsonl, processed.txt
/srv/sentry/forks/         fork_events.jsonl
/var/lib/clickhouse/       hot data — TTL 30–90d, export cold partitions to R2
<bean node db dir>         chain DB (grows ~tens of GB/year from the snapshot point)
```

R2: raw CBOR archive + ClickHouse cold exports + nightly backups. Free egress ⇒ re-reads/repro
from anywhere cost nothing.

## 4. Bring-up order

1. **OS + RAID1**, JDK 25, nix (for the validator), ClickHouse, caddy.
2. **caddy** → TLS/mTLS, proxy `https://ingest.…` → `127.0.0.1:8666`.
3. **ClickHouse**: `clickhouse-client --multiquery < config/sentry-clickhouse/schema.sql`; set the
   memory cap + a TTL on `sentry.events`.
4. **Validator**: `make snapshot NETWORK=preview`, then run the node (`make node` / the node dist
   inside nix) with a fixed `-Xmx`. (The validator's accept/reject *adapter* is a future build —
   for now it follows + validates the chain; see infra §2.)
5. **ingest**: `sentry-ingest/build/install/sentry-ingest/bin/sentry-ingest config/sentry-ingest.properties`
   (or `make sentry-ingest`) — writes `events.jsonl` + `events.cbor.log` + `raw/`.
6. **enricher** + **fork-tracker**: point both at the ingest data dir (`forktracker.data.dir` /
   `enricher.data.dir`); they poll and emit their JSONL.
7. **ClickHouse load**: `config/sentry-clickhouse/load.sh /srv/sentry/ingest /srv/sentry/enriched`
   on a cron (or stream later).
8. **Edge sentries**: set each agent's `collector.url=https://ingest.…` (else they write locally).

Run 5–7 as **systemd units** (one per service, `Restart=on-failure`), not `make`/gradle — the
distributions are self-contained JVM launchers.

## 5. Watch list

- **Validator heap vs ClickHouse memory** — the tight pair on 64 GB. If they collide on mainnet,
  the clean fix is to split ClickHouse onto a second cheap box (the validator + ingest stay here).
- **ClickHouse retention** — keep hot data on a TTL; old partitions → R2.
- **`raw/` small-file count** — upload to R2 promptly so the local dir stays small (SSD handles it,
  but don't let it grow unbounded).
- **Chain DB growth** — tens of GB/year; fine on 512 GB for years, monitor on mainnet.
