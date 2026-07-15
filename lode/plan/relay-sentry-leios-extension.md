---
type: Plan
title: "Relay + sentry cleanup and leios extension (app-name decision, 256 MB, per-network hot keys, :3003 leios)"
---

# Relay + sentry cleanup and leios extension

> Source refresh, 2026-07-05: the active Fly `leios` process group now runs
> `/entrypoint-leios-relay.sh`, not the older public-hub follower. `cloud/relay-fly/fly.toml` sets
> `LEIOS_LISTEN=3003` and `LEIOS_UPSTREAM_LISTEN=4003`, and the script's dry-run/test path emits
> `LEIOS_MODE=producer-dial-in`. The older `entrypoint-leios.sh`
> `public-upstream`/`producer-fanout` modes are historical/test-covered only.
>
> **Source refresh, 2026-07-15 (#101 LANDED):** the separate `leios` process group is **retired** — leios
> is now the third `RELAY_NETWORKS` entry in the ONE `relays` JVM (preview+preprod+leios), so `bean-relays`
> is **6 machines (1/region), not 12**. `entrypoint-leios-relay.sh` is deleted; its `:3003`/`:4003`
> services + `LEIOS_*` env moved into the `relays` group (ports unchanged). Per-network fault isolation
> (A1–A6) + `[env] JVM_XMX=48m`. Full plan + landing:
> [relay-unified-single-jvm.md](relay-unified-single-jvm.md).

Four owner-requested changes to the fly relay (`cloud/relay-fly`, app `bean-relays`) and sentry
(`cloud/sentry-fly`, current app `bean-sentry-preview`), plus the adoption context that reframes the
leios piece.

1. Keep the sentry Fly app name `bean-sentry-preview` unless product requirements change; current
   source and handoffs no longer treat `bean-sentry` as a pending rename.
2. Lock the deploy tier to **256 MB** (kill the doc mismatch that claimed 512 MB).
3. Keys policy: testnets **share cold + VRF keys**, but each network gets its **own hot keys**.
4. Extend the relay **and** sentry to **leios (magic 164)** on port **3003** (not 3004 — see the map).

## Canonical port map (the thing to always remember)

Also encoded in the repo `CLAUDE.md` ("Deployment topology & fly port map"). Identical network→port
mapping across both fly apps:

| network | magic | sentry inbound | relay fan-out (peers fetch) | relay upstream-listen (producer dials in) |
|---|---|---|---|---|
| mainnet | 764824073 | **3000** | — (no mainnet relay yet) | — |
| preview | 2 | **3001** | 3001 | 4001 |
| preprod | 1 | **3002** | 3002 | 4002 |
| leios | 164 | **3003** | 3003 | 4003 |

- Scheme: fan-out / sentry-inbound = **300x**; relay upstream-listen = **400x**; last digit matched.
- mainnet is pinned to **3000** (sentry IPs join `relays.zw3rkpool.com:3000` — no re-registration).
- **3003 is not a conflict** with the local stock-node oracle (`scripts/oracle.sh`, also 3003):
  different machine, and fly `internal_port`s are per-microVM.
- **3004 was the original ask; 3003 is the aligned slot** (3000/1/2/3 = mainnet/preview/preprod/leios).

---

## Reality check — the leios reframe

The owner's real question is *"what do we need for our forged leios blocks to be adopted?"* The relay is a
**minor piece** of that. A Linear-Leios ranking block (RB) with an empty `leios_cert` is a valid standalone
block (EB inclusion is opportunistic per CIP-0164), so an RB-only fan-out relay **can** diffuse our RBs once
the producer is legitimately elected — but the relay unblocks nothing itself. The dominant blockers are
producer/ledger/operator-side and live on the **`leios-m8` branch**, not master:

| # | Adoption blocker | Status (leios-m8) | Evidence |
|---|---|---|---|
| 1 | Stock cardano-node adopts a bean Dijkstra arm-8 RB (M3.5 inverse) | **OPEN** — only bean↔bean on magic-42 | `multi-bean-devnet-recipe.md:118` |
| 2 | Operator gating on real magic-164 (faucet stake, pool reg, peering) | **OPEN** (owner-gated) | `leios-participation.md:120-135` |
| 3 | From-genesis σ + η + CertState (leader election) | **PARTIAL** — built, magic-42-proven, not stock-verified | #51/#117/#119 in `FullNodeMain` |
| 4 | EB→UTxO live fetch wiring (`--leios-wire none` fetches nothing) | **PARTIAL/OPEN** | `from-genesis-utxo-eb-gap.md:88-95` |
| 5 | EB/vote/cert interop (demo wire pre-freeze; Fait-Accompli ≠ prototype's everyone-votes+trustNoVerify) | **PARTIAL** | `testnet-wire.md:73-138` |
| 6-8 | RB forge (KES/VRF/arm-8), handshake+follow magic-164, Dijkstra major-12 | **DONE** | #47/#48, `testnet-wire.md:32-71` |

**Branch fact:** master cannot decode Dijkstra blocks ("byte codecs gated on the CDDL freeze"). The
Dijkstra follow/decode + leios producer live on `leios-m8`. So the **leios relay/sentry build from
`leios-m8`** — config on master would connect but choke on the first Dijkstra block.

---

## Part A — master-safe, no leios runtime dependency

Do on a feature branch off master (all files are byte-identical to master today).

- **A1 · 256 MB tier** *(item 2)* — DONE. `Makefile:337` 512→256; `relay-fly-deploy.md` stale
  single-network/512 prerequisite rewritten to the current 256 MB multi-network reality; the "bump to
  512 if OOM" lines in `relay-fly/README.md` + `relay-fly/fly.toml` demoted to a *proven-OOM last
  resort*. **Untouched:** the unrelated block-store `512MB` default (`SealPolicy`/`HistoryRetention`/
  ADR-0020/0024 — different concept).
- **A2 · Sentry Fly app name** *(item 1, superseded)* — DECIDED: keep `bean-sentry-preview`.
  Current `cloud/sentry-fly/fly.toml` and the hardening handoffs target the existing app name; the old
  rename migration runbook is historical and owner-gated only if product requirements change.
- **A3 · Keys policy** *(item 3)* — DONE (docs). Testnets share cold + VRF keys; each network gets its
  own **relay-auth** hot credential (distinct `counter`) **and** its own **KES + opcert** (own
  key-period counter). Encoded in `keys/README.md` (local), `multi-network-relay.md`, and `CLAUDE.md`.
  Minting `keys/BEAN1/relay-auth.{preprod,leios}.{skey,cert}` is an offline keygen op (AK2/AK3).
- **A4 · Relay `magic=` grammar** *(item 4, master-valid half)* — ✅ DONE (master `57f743644`, in
  leios-m8 via rebase; RelayMainTest 27 green). An optional `magic=<n>` key
  on the relay `--net` spec (`RelayMain.parseNetSpec`) + a `<NET>_MAGIC` var in
  `cloud/relay-fly/entrypoint.sh`, mirroring the sentry's `Network.of(tag,magic)`. Without it the relay
  resolves magic **by name only** (`NetworkTarget.resolve`, throws on `leios`). TDD: `magic=164` parses;
  a custom-magic net without `magic=` and not built-in → clear error. Prerequisite for B2; useful on its
  own (any custom-magic devnet). *(The sentry already supports `SENTRY_<NET>_MAGIC` — no code needed
  there.)*

## Part B — leios relay + sentry on :3003 (build from `leios-m8`)

- **B1 · Leios sentry :3003** — ✅ DONE (leios-m8 `56baf7a0c`). `SENTRY_NETWORKS += leios`,
  `SENTRY_LEIOS_MAGIC="164"` (required — leios is not a built-in tag), `SENTRY_LEIOS_PEERS=
  "leios-node.play.dev.cardano.org:3001"`, `SENTRY_LEIOS_INBOUND_PORT="3003"`, a `[[services]]` for
  3003. Captures magic-164 mempool immediately, independent of block adoption. Soak RSS < 150 (4th net);
  bump to 512 only on a proven OOM.
- **B2 · Leios relay :3003/:4003** — ✅ DONE (leios-m8 `56baf7a0c`). Topology-i (our
  leios producer dials `:4003`, per the owner's choice): `RELAY_NETWORKS += leios`,
  `LEIOS_LISTEN="3003"`, `LEIOS_UPSTREAM_LISTEN="4003"`, `LEIOS_MAGIC="164"`,
  `LEIOS_POOL_COLD_VKEY=271e1e53…` (shared cold key), `[[services]]` 3003+4003. **Inert until a leios
  producer exists to dial in**, and it fans out **RBs only** (no EB/vote — that lives in the producer's
  `NodeFollower`/`LeiosRelayStore`, not the relay).
- **B3 · The actual adoption work (producer/operator, not relay)** — blockers #1/#3/#4/#2 above.
  Drafted as its own milestone: [leios-block-adoption-milestone.md](leios-block-adoption-milestone.md)
  — σ/η exactness + stock cross-verify (B3.1), prototype-node adopts a bean empty RB (B3.2), real-net
  RB-only adoption (B3.3, the headline), EB→UTxO fetch (B3.4), full EB/vote/cert interop (B3.5).

## Sequencing

A1/A3 are done (docs/config) and A2 is superseded by the keep-current-name decision. A4 next (code +
TDD, master). Then rebase A4 into `leios-m8` and add B1/B2 there. B3 is a separate adoption
milestone.

## Commits

`docs(claude): document handoff-document convention` (pre-existing staged) · `docs: encode relay/sentry
fly port map (leios=3003)` · `docs(relay): lock 256mb tier, demote 512 fallback` · historical
`docs(sentry): rename fly app to bean-sentry + migration runbook` superseded by the keep-name decision ·
`docs(keys): per-network hot keys over shared cold keys` ·
`docs(plan): relay/sentry cleanup + leios extension` · (A4) `relay: allow explicit magic= in --net spec`.
