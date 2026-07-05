---
type: Runbook
title: "Runbook — rename the fly sentry app bean-sentry-preview → bean-sentry (owner-gated)"
---

# Runbook — rename `bean-sentry-preview` → `bean-sentry` (owner-gated)

> **DECISION (2026-07-04): DO NOT RENAME — keep `bean-sentry-preview`.** The fly app name is INTERNAL
> only (sentries are reached via the `zw3rkpool.com` relay DNS, never `<app>.fly.dev`), so a rename buys
> nothing functional, while the app's dedicated IPs (**v4 137.66.56.242, v6 2a09:8280:1::12f:d029:0**) are
> load-bearing — they're in the A+AAAA records of BOTH `relays.zw3rkpool.com` (mainnet :3000) and
> `x.zw3rkpool.com` (preprod :3002), 1-of-3 relays in each round-robin (verified via dig, 2026-07-04).
> `cloud/sentry-fly/fly.toml` has been **reverted to `app = "bean-sentry-preview"`** to match the live app
> (a bare `fly deploy` against the non-existent `bean-sentry` 404s — that mismatch was the symptom that
> surfaced all this). This runbook is **retained only as the procedure IF the decision is ever revisited** —
> do not execute it otherwise. A blast-radius summary also lives inline at the top of `fly.toml`.

The sentry app was originally created as `bean-sentry-preview` but has long served **preview + preprod +
mainnet + leios** (`SENTRY_NETWORKS`), so the name is cosmetically misleading. fly has **no in-place
rename**, so switching names is a create-new / migrate / destroy-old operation (steps below).

> **Owner-gated.** `fly apps create` / IP allocation / secrets / `deploy` / DNS edits create billed,
> public, on-chain-adjacent infrastructure. The agent does **not** run these — do them yourself (or
> explicitly authorise each step).

## Why this is not just an `app =` edit

The live `bean-sentry-preview` app owns state that must be reproduced or moved:

- **Dedicated IPs** — IPv4 `137.66.56.242` ($2/mo) + IPv6 `2a09:8280:1::12f:d029:0`. These are (a) set in
  `SENTRY_ADVERTISE_V4/V6` (`cloud/sentry-fly/fly.toml`) and (b) **added to the mainnet DNS round-robin
  `relays.zw3rkpool.com:3000`** so mainnet peers dial the sentry without a pool re-registration. fly
  assigns a *new* IP on allocate — you **cannot** carry `137.66.56.242` to the new app — so the rename
  **requires a DNS update** to `relays.zw3rkpool.com`.
- **Secrets** — `SENTRY_COORDINATOR_TOKEN`, `SENTRY_COLLECTOR_TOKEN` (never in `fly.toml`).
- **12 regional machines** (`SENTRY_REGIONS`).

## Zero-gap migration (new app up + verified before old is destroyed)

```bash
cd cloud/sentry-fly
# 1. create the new app + allocate its IPs
fly apps create bean-sentry
nix develop ../..#sentry-fly -c fly ips allocate-v6 -a bean-sentry            # free
nix develop ../..#sentry-fly -c fly ips allocate-v4 -a bean-sentry            # $2/mo → NOTE the new IP

# 2. move the secrets
nix develop ../..#sentry-fly -c fly secrets set -a bean-sentry \
    SENTRY_COORDINATOR_TOKEN=<token> SENTRY_COLLECTOR_TOKEN=<token>

# 3. point fly.toml at the NEW IPs (fly.toml already has app = "bean-sentry")
#    edit SENTRY_ADVERTISE_V4 / SENTRY_ADVERTISE_V6 to the IPs from step 1

# 4. deploy + scale, then VERIFY capture before touching DNS or the old app
make sentry-fly-deploy
make sentry-fly-scale            # 12 regions (SENTRY_REGIONS)
make sentry-fly-logs             # expect the heartbeat with in=<inbound peers> per network
```

5. **Update `relays.zw3rkpool.com` DNS** — add the new v4/v6 to the `:3000` round-robin; **keep the old
   IP in place** until the old app's long-lived connections drain (peers reconnect to the new IP over
   the next churn cycle).
6. **Only after the new app is healthy and drained:** `fly apps destroy bean-sentry-preview` — this
   **releases the old dedicated IPv4 last**, and removes it from any remaining DNS entry first.

## Roll-back

If capture regresses on `bean-sentry`, the old app is still running until step 6 — revert `fly.toml`
(`app`, `SENTRY_ADVERTISE_*`) and `make sentry-fly-deploy` targets `bean-sentry-preview` again. Remove
the new IPs from DNS.

## Historical migration notes

The earlier config/docs attempt to move to `bean-sentry` has been superseded. Current
`cloud/sentry-fly/fly.toml` uses `app = "bean-sentry-preview"`, and
[relay-sentry-leios-extension.md](../plan/relay-sentry-leios-extension.md) records the keep-name
decision. Treat the steps above as a future migration procedure only if the 2026-07-04 decision is
reopened.

**Intentionally left as `bean-sentry-preview`** (they reference the *current live* app, which does not
rename until this runbook runs): operational `fly … -a bean-sentry-preview` commands against the running
app (e.g. `bean-sentry-deploy.md:103`), dated state snapshots (`bean-sentry-deploy.md:40`, "verified
2026-06-24"), the `bean-sentry-deploy-handoff.md` handoff, the two `lode/research/bean-sentry/*` RCAs
(accurate for their time), and the frozen `lode/reports/cnt-dex-ops-*/` bundle. Flip these to
`bean-sentry` as part of step 6 (once the old app is destroyed).
