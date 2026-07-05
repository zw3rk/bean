---
title: "Runbook - forge adoption operational gates"
type: Runbook
---

# Runbook - forge adoption operational gates

This is the evidence gate for FAD-10, FAD-11, FAD-14, and FAD-15. It turns relay reach,
relay memory/fan-out soak, Leios topology, and darwin-2 host pressure into measurable release
criteria instead of assumptions.

## Evidence inputs

Collect these periodically before a rollout and keep the CSVs under `reports/`:

```bash
scripts/relay-reach-sample.sh
scripts/darwin2-resource-sample.sh
scripts/forge-adoption-ops-gate.sh
```

`relay-reach-sample.sh` writes `reports/relay-reach-trend.csv` with, per network:

- `window_blocks`
- `blocks_ext_pulled`
- `ext_pulls`
- `ext_announces`
- `ext_parked_peak`
- `ext_peak`

Useful overrides:

- `REPO`: checkout that owns the `reports/` directory.
- `RELAY_REACH_APP`: Fly app, default `bean-relays`.
- `RELAY_REACH_NETS`: networks to sample, default `preprod preview`.
- `RELAY_REACH_WINDOW_MIN`: relay diffusion lookback window, default `35`.
- `RELAY_REACH_DEVSHELL`: Fly relay devshell path, default `$REPO/cloud/relay-fly`.

`darwin2-resource-sample.sh` writes `reports/darwin2-resources.csv` with host CPU/load/memory/swap
and per-JVM RSS/CPU/GC count/GC time for preview, preprod, and leios.

`forge-adoption-ops-gate.sh` also reads producer CSVs from `FORGE_CSV_DIR`:

- `forge-metrics-<network>.csv` for recent `wake_ms` maxima.
- `forge-loop-health-<network>.csv` for slot-leap rows written when the consolidated loop wakes
  after skipping slots.

## Gate defaults

`scripts/forge-adoption-ops-gate.sh` fails unless the latest sampled evidence satisfies:

- `window_blocks >= 3`
- `blocks_ext_pulled / window_blocks >= 0.90`
- `ext_parked_peak >= 1`
- darwin-2 `phys_unused_mb >= 512`
- darwin-2 `swap_mb <= 512`
- darwin-2 `cpu_pct <= 90`
- darwin-2 `load1 <= 8`
- each producer JVM RSS `<= 3300 MB`
- each producer JVM CPU `<= 250%`
- each producer JVM GC delta `<= 1000 ms` and `<= 50` collections between samples
- max recent forge `wake_ms <= 50` over the last `20` forge metric rows
- no `forge-loop-health` data rows

Override only in the command environment, and record the override in the handoff:

```bash
MIN_EXT_PULL_RATIO=0.95 MIN_EXT_PARKED_PEAK=3 MAX_FORGE_WAKE_MS=40 \
  scripts/forge-adoption-ops-gate.sh
```

## FAD-10 relay reach

Pass condition:

- every active producer network has recent relay reach samples,
- at least 90% of blocks in the sample window had one or more external pulls,
- `zero_ext_pull_blocks` is explained if non-zero,
- `ext_parked_peak` is non-zero before claiming relay reach is adequate.

Fail action:

- keep the producer-to-relay opaque endpoint contract unchanged,
- add deterministic downstreams or cooperating relays if PeerSharing gossip does not produce enough
  external pulls,
- do not roll adoption claims forward until the next sample window passes.

## FAD-11 Leios topology

The active Fly `leios` process is the producer-dial-in light relay:
`cloud/relay-fly/fly.toml` runs `/entrypoint-leios-relay.sh`, the NAT'd bean Leios producer dials
`:4003`, and the relay fans that RB chain out on `:3003`. The older `entrypoint-leios.sh`
`public-upstream` / `producer-fanout` modes are still test-covered, but they are not the active Fly
Leios process.

Producer-dial-in acceptance:

- keep `fly.toml` process `leios = "/entrypoint-leios-relay.sh"`,
- set `LEIOS_UPSTREAM_LISTEN=4003`, `LEIOS_LISTEN=3003`, `LEIOS_MAGIC=164`, and
  `LEIOS_POOL_COLD_VKEY` for the producer's relay-auth gate,
- run `scripts/test/leios-relay-topology-test.sh` after changing the entrypoint or Fly env,
- capture dry-run/startup logs showing `LEIOS_MODE=producer-dial-in` and a spec containing
  `leios:listen=3003,upstream-listen=4003`,
- capture a relay health sample proving `:3003` follows the bean producer tip:
  `RELAY_HEALTH_TARGETS=leios:localhost:3003:164 RELAY_HEALTH_TIP=<slot>:<hash> make relay-fly-health`,
- keep at least one independent non-Fly topology path for Leios before claiming 90%+ adoption.

## FAD-14 relay memory/fan-out soak

A 256 MB relay remains acceptable only while the soak evidence says it is acceptable.

Before increasing rollout pressure:

```bash
scripts/relay-reach-sample.sh
scripts/forge-adoption-ops-gate.sh
```

Then run an adversarial BlockFetch/fan-out soak against preview and preprod:

- many public peers,
- slow readers,
- large BlockFetch ranges,
- mixed preview/preprod traffic,
- one full leader-slot window minimum.

Pass condition:

- no OOM restart,
- no sustained reach collapse,
- no block window with zero external pulls after a forge,
- relay RSS remains below the Fly 256 MB practical ceiling.

Escalate to 512 MB only with a failing 256 MB soak attached to the handoff.

## FAD-15 darwin-2 host SLO

Pass condition from `forge-adoption-ops-gate.sh`:

- no swap pressure,
- CPU and load below thresholds,
- each JVM remains within the 3 GB heap budget,
- each JVM remains below the CPU and GC-delta thresholds,
- forge reports are fresh, show no slot leaps, and have acceptable `wake_ms`.

Fail action:

- lower per-network spin windows before disabling spin globally,
- move Leios off the co-hosted box if it competes with preview/preprod leader slots,
- pin or separate producers if slot-boundary contention repeats,
- do not enable stricter forge-veto enforcement while host pressure is failing.
