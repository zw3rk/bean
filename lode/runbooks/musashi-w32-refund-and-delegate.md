---
type: Runbook
title: "Musashi w32 respin — faucet funding, pool re-registration, delegation"
---

# Musashi w32 — refund + re-register + delegate (hand-off script)

**Audience.** An agent with computer-use (browser) on the operator desktop, plus SSH to
`aarch64-darwin-2`. Part A is browser work. Parts B–C are CLI on the box.

## 0. Read this before starting

**Network facts (verified 2026-08-11):**

| | |
|---|---|
| network magic | `164` |
| systemStart | `2026-07-01T00:00:00Z` |
| epochLength / slotLength | `86400` / `1s` |
| bootstrap relay | `leios-node.play.dev.cardano.org:3001` |
| faucet | `https://faucet.leios.play.dev.cardano.org/basic-faucet` |
| config | `https://book.play.dev.cardano.org/environments-pre/leios/` |
| pool keys | `aarch64-darwin-2:~/bean/keys-leios/{BEAN1..BEAN10,JAVA0..JAVA9}` |

**BLOCKER — read this or you will waste the faucet's rate limit.**
As of 2026-08-11 the bean leios producer **cannot sync the respun chain**. It is empty (`tip -1`)
and rejects every peer header with `HEADER_CRYPTO … header slot 0 failed KES/VRF/op-cert` while
syncing from origin. A full `db/leios` wipe was performed and did **not** fix it (the old db is
preserved at `~/bean/leios/db/leios.pre-w32-20260811T111649Z`).

Consequences:
- **Part A (faucet) can run now.** Funds land on-chain and persist; nothing is wasted.
- **Parts B and C cannot complete** until the node syncs, because submitting a registration or
  delegation transaction requires a synced node with a current UTxO set.

Do Part A. Stop at Part B unless someone confirms the node is syncing.

**Safety rules.**
- Never `pkill -f FullNodeMain` on that box — it runs **three** producers (preview :3001,
  preprod :3002, leios :3003). Scope anything to the unique marker
  `leios-node.play.dev.cardano.org:3001:164`.
- Never edit scripts in place on the box; they are git-tracked.
- Do not touch `~/bean/keys-leios/*/` private keys. Read `.addr` and `.id` files only.
- Disk on darwin-2 is at **93% (14 GiB free)**. Delete
  `~/bean/leios/db/leios.pre-w32-*` once sync is confirmed working.

## Part A — faucet funding (computer use)

**Never transcribe an address by hand.** Pull them from the box first:

```bash
ssh aarch64-darwin-2 'cd ~/bean/keys-leios && for d in */; do p=${d%/}; \
  printf "%s %s\n" "$p" "$(cat $p/payment.addr)"; done' | tee /tmp/musashi-addrs.txt
```

That yields 20 lines, `POOL addr_test1…`. For each line:

1. Open `https://faucet.leios.play.dev.cardano.org/basic-faucet`.
2. Paste the `addr_test1…` value into the address field. **Paste, never type** — a single wrong
   character sends funds to an unrecoverable address.
3. Before submitting, verify the pasted value matches the source line exactly, including the last
   6 characters.
4. Submit. Record the result verbatim (tx hash, or the error/rate-limit text).
5. If rate-limited, record which pools remain and stop; do not retry in a loop.

Append every outcome to `/tmp/musashi-faucet-results.txt` as `POOL <status> <txid-or-error>` and
report the file at the end.

### Faucet economics — measured 2026-08-12, do not re-derive

- **Grant: 10,000.000000 ADA NET on-chain** per successful request. The JSON response *reports*
  `10_000_200_000` lovelace (10,000.2), but the UTxO that actually lands is exactly
  `10000.000000 ADA` — verified 2026-08-12 by querying the live node (below). Budget on the net
  figure, not the reported one. Response shape:
  `{"amount":{"lovelace":...},"txid":"...","txin":"..."}`.
- **Verified landing (BEAN1, 2026-08-12):**
  ```
  fff911ba60c7c5b4ae504c727e57326f696056cd405387199e2af5dbc0a23ea4#0  10000.000000 ADA
  ```
- **Rate limit is PER REQUESTER, NOT per address.** Confirmed empirically: BEAN1 funded
  successfully, then a request for BEAN2 — a different, never-funded address — was refused with
  `{"error":{"tag":"FaucetWebErrorRateLimitExeeeded","contents":[86258.4,"<addr>"]}}`.
  **86,258 s ≈ 23h58m cooldown.** So "fund all 20 pool addresses separately" does **not** work;
  you get one grant per ~24h regardless of which address you name.
- **Both forms are reCAPTCHA-gated**, so this cannot be automated end-to-end. A human must tick the
  box for every single request. An agent can prepare the address and submit after the tick.
- **Cost per pool = 502 ADA** (`poolDeposit` 500 + `keyDeposit` 2). So **one grant covers 19
  pools**, leaving ~462 ADA for fees. 20 pools need 10,040 ADA — about 40 short of a single grant.
- **w32 protocol params, read from the LIVE node 2026-08-12** (`bean-pool-ops query-pparams
  --socket <tunnel> --magic 164`), not from genesis — these are authoritative:

  | param | lovelace | ADA |
  |---|---|---|
  | `minFeeA` | 44 | — |
  | `minFeeB` | 155381 | — |
  | `keyDeposit` | 2000000 | 2 |
  | `poolDeposit` | 500000000 | 500 |
  | **`minPoolCost`** | **170000000** | **170** |

  `minPoolCost` is **not** a registration cost — it is the floor on the pool's declared fixed cost
  per epoch, so it does not change the funding math. But the registration must declare
  `cost >= 170 ADA` or it is invalid. Historic bean pool params are margin 100%, pledge 0,
  `cost = minPoolCost` — which on this network now means **170 ADA**, not whatever the old
  network's floor was.
- **Get an API key.** The `api key(optional)` field on both forms is the intended path for an
  operator running 20 pools; ask the Leios team rather than pacing one grant per day. Do not let an
  agent enter the key — that is a credential.

### How to verify funds actually landed (no cardano-cli needed)

`cardano-cli` cannot `query utxo` in the Dijkstra era ("Dijkstra is not yet supported",
cardano-api 10.25), and darwin-2 has no `cardano-cli` on PATH at all. Use the **pre-split
bean-wallet install** over an SSH-tunnelled N2C socket. It still runs — its `lib/` is internally
consistent `io.iohk`, and the package-split trap only bites when *mixing* jars:

```bash
SOCK=/tmp/leios-n2c.sock; rm -f $SOCK
ssh -o ExitOnForwardFailure=yes -f -N \
    -L $SOCK:/Users/angerman/bean/leios/db/leios/node.socket aarch64-darwin-2

cd <cardano-bean>/bean-wallet/build/install/bean-wallet
nix develop -c ./bin/bean-wallet query-utxo --socket $SOCK --magic 164 --address addr_test1…
```

The node must be caught up (`network 0` in its log) or a fresh tx will not be visible yet.
Commands available: `query-balance`, `query-utxo`, `send`, `mnemonic-gen`, `mnemonic-info`,
`daemon`, `gui`. **There is no pool-registration command** — that gap is what
`~/Projects/iohk/bean-pool-ops` is being built to close.

### Delegation — SEQUENCING, read before spending a request

The second form on the same page takes a **pool id** and delegates to it. Same CAPTCHA gate.

**Do not request delegation before the pool is registered.** The w32 respin started a brand-new
chain on 2026-08-07; every prior registration is gone, and nothing has been submitted to it since
(no submit tooling). So as of 2026-08-12 **no bean pool is registered** and a delegation naming
one has nothing to delegate to.

- Whether the limiter keys on source IP, cookie, or reCAPTCHA identity is **not established** —
  the error returns only `[secondsRemaining, address]`. Do not assume a different IP resets it.

Correct order: **register (with `leios_key`) → delegate → verify σ > 0.**

#### Measured 2026-08-12 — the delegation form ACCEPTS an unregistered pool id

Attempted anyway, deliberately, for BEAN1 `pool1f888ynxw7n6vnehhjdv0r4hehp2dqdyzemyczercgxuq5xz3d5l`:

```
GET /delegate?g-recaptcha-response=…&poolid=pool1f888yn…&api_key=
{"success":true,"txid":"e8de376bbc3023a0699a2eafd2bc0db39676b5bf303ec272d02e8f03fa6f1d31"}
```

Two things this establishes, and one it does not:

1. **The delegation form did not refuse on rate-limit** while the funding form had been refusing.
   That is *evidence* the two forms use separate limiters, but **not proof** — the funding cooldown
   (86,258 s, measured earlier) may simply have expired by then. Do not record "separate limiters"
   as fact until a delegation succeeds while a funding request is demonstrably still refused.
2. **The faucet does not validate that the pool is registered.** It returned `success` for a pool
   that does not exist on this chain.

**`success` here means "the faucet submitted a transaction", not "the ledger accepted it".** A
delegation naming an unregistered pool should be rejected by the DELEG rule
(`DelegateeNotRegisteredDELEG`). Treat this txid as UNVERIFIED until checked on-chain. **Do not
assume BEAN1 has stake because this call returned success.** Re-delegate after registration lands.

**Do not** request funds to `base.addr` — use `payment.addr`. The base address carries the staking
part and is the delegation target, not the funding target.

## Part B — pool re-registration (CLI, BLOCKED on sync)

A respin discards all prior registrations. Each of the 20 pools must be re-registered, and w32 adds
a requirement:

> A pool now votes only if its node is started with `--shelley-bls-key` pointing at the BLS signing
> key **whose verification key is registered on-chain** (`leios_key` in `pool_params`).

So registration must now carry `leios_key` = `[ leios_pubkey (96 bytes), leios_possessionproof (48
bytes) ]`. Bean already decodes and validates that field correctly; what does not yet exist is
bean-side generation/holding of the BLS signing key — tracked as **task #47**.

Therefore: **do not attempt Part B until task #47 lands.** Registering without a `leios_key` produces
a pool that can never vote, and re-registering later costs another round of deposits and epochs.

## Part C — delegation (CLI, BLOCKED on Part B)

Delegating to unregistered pools is a no-op, so Part C follows Part B. When unblocked, delegation is
transaction-submission work **outside this repo** — there is no transaction/certificate builder and no
`bean-wallet` CLI here (the split removed it; only orphaned `bean-wallet/build/` artifacts remain, and
`lode/runbooks/bean-wallet-cli.md` does not exist). This repo can now BUILD a registration certificate
carrying `leios_key` (`PoolRegistrationCert`), but assembling and submitting the transaction is
owner-side tooling. Historically ~1M test ada
per pool was needed to seat a pool visibly in the explorer (see the JAVA0-9 unseated history,
task #42).

Order matters: **faucet → register (with `leios_key`) → delegate → verify σ > 0.**

## Report back

1. `/tmp/musashi-faucet-results.txt` contents, verbatim.
2. Which pools are funded and which were rate-limited.
3. Confirmation that Parts B and C were **not** attempted, or if they were, exactly what was
   submitted and the tx ids.
