---
type: Runbook
title: Leios (magic-164) stake-pool re-registration with bean-wallet
date: 2026-07-16
---

# Leios / Musashi pool re-registration (metadata & parameter updates)

How to (re-)register a zw3rk stake pool on the **Musashi Leios testnet**
(magic 164) using **bean's own Dijkstra-native tooling** — the durable
replacement for the retired `/tmp/leios-cli` path.

## Why this exists (the tooling gap)

The Dijkstra-aware CLI path earlier registrations used is gone:

- `~/bean/tools/cardano-cli` is cardano-api **10.25**; it `query tip`s magic-164
  but fails `query utxo` / `transaction build`:
  `shelleyBasedEraConstraints: Dijkstra is not yet supported`.
- `/tmp/leios-cli` (a Dijkstra-capable CLI) lived in `/tmp` and is cleared on reboot.

`bean-wallet` is **era-agnostic by construction**: it queries the funding UTxO and
submits over the node's N2C socket on magic 164. The new
`:bean-wallet:poolReregister` task builds/signs/submits a `pool_registration`
certificate directly (source: `bean-wallet/.../reg/`).

> The re-registration flow is now also namespaced under the unified headless
> CLI — `gradle :bean-wallet:cli --args="pool reregister …"` — alongside
> `send` and `braid` (payment + load-gen chains over the same N2C path). See
> [bean-wallet-cli.md](bean-wallet-cli.md); `:bean-wallet:poolReregister`
> keeps working and drives the same code.

## Key facts

- A **re-registration** of an already-registered pool (metadata / parameter update)
  charges **no deposit**. The tx balances `input = change + fee` — no stake-key
  registration, no delegation, no 500-ADA pool deposit. (Confirmed against JAVA6's
  epoch-17 on-chain update: `deposit=0`.)
- Witnesses required: the **funding payment key** (owns the input), the pool
  **cold key** (operator), and **each owner's stake key**. `RegSigner` de-dups.
- The pool's **ticker resolves** from the off-chain metadata JSON at the anchor
  URL; the on-chain part is the `pool_metadata = [url, hash]` in the cert.
  kleioscan fetches + verifies the JSON asynchronously, so `ticker` may lag the
  on-chain landing by minutes even once `metadata_url`/`metadata_hash` are set.
- zw3rk leios pools use **two `single_host_name` relays**,
  `x.zw3rkpool.com:3003` and `y.zw3rkpool.com:3003`. Match this shape.
- The tx is submitted **Conway-shaped**; on a Dijkstra tip the node reshapes it to
  the native 3-element form at mempool admission and diffuses it on the Dijkstra
  arm (`FullNodeMain` `setDijkstraTip`). The body — hence the txid — is unchanged.
- Params (project convention): `pledge 0`, `margin 1/1` (100%), `cost 170000000`
  (minPoolCost).

## The durable method (SSH socket tunnel + bean-wallet, run locally)

Keys live on `darwin-2`; the node's N2C socket is there too. Run bean-wallet on
your workstation against a **forwarded unix socket** — no build/deploy on the box.

1. **Forward the leios N2C socket** (OpenSSH supports unix→unix `-L`):

   ```sh
   ssh -f -N -L /tmp/leios.sock:/Users/angerman/bean/leios/db/leios/node.socket darwin-2
   ```

2. **Copy the needed testnet signing keys** to a gitignored scratch dir
   (funding `payment.skey` + the pool's `cold.skey` + `stake.skey`). These are
   **testnet** keys; never `git add` them.

   ```sh
   scp darwin-2:'~/bean/keys-leios/BEAN1/payment.skey' /tmp/keys/BEAN1.payment.skey
   scp darwin-2:'~/bean/keys-leios/JAVA7/cold.skey'    /tmp/keys/JAVA7.cold.skey
   scp darwin-2:'~/bean/keys-leios/JAVA7/stake.skey'   /tmp/keys/JAVA7.stake.skey
   ```

3. **Confirm connectivity + the funding UTxO** (BEAN1 is the frontier):

   ```sh
   nix develop -c gradle :bean-wallet:walletCli --console=plain --offline \
     -PwalletArgs="query-utxo --socket /tmp/leios.sock --magic 164 \
       --address addr_test1vq06amqepfyc70ulay23rj08dvfvqltafuj3sn2nvvzrj7g96tj2v"
   ```

4. **Dry-run first** (`--dry-run`, no `--socket` → fully offline; pin `--input`).
   Inspect the printed cert / body / txid / signed-tx and verify each witness
   vkey hashes to the expected operator / owner / funding key (blake2b-224).

5. **Verify current state on kleioscan, then submit** (never double-submit —
   each first-time pool-reg is a 500-ADA deposit; an update is fee-only but still
   verify the pool actually needs it):

   ```sh
   REG="--socket /tmp/leios.sock --magic 164 \
     --input <txidHex#ix> --input-value <lovelace> \
     --change-addr addr_test1vq06amqepfyc70ulay23rj08dvfvqltafuj3sn2nvvzrj7g96tj2v \
     --fee 500000 \
     --operator <hex28> --vrf <hex32> --pledge 0 --cost 170000000 --margin 1/1 \
     --reward-account <hex29> --owner <hex28> \
     --relay 3003:x.zw3rkpool.com --relay 3003:y.zw3rkpool.com \
     --metadata-url https://raw.githubusercontent.com/angerman/aux/master/<NAME>.json \
     --metadata-hash <blake2b256-of-the-json> \
     --funding-skey /tmp/keys/BEAN1.payment.skey \
     --sign-key /tmp/keys/<NAME>.cold.skey,/tmp/keys/<NAME>.stake.skey"
   nix develop -c gradle :bean-wallet:poolReregister --console=plain --offline -PregArgs="$REG"
   ```

   The metadata hash is `blake2b(<NAME>.json, digest_size=32)` of the file at the
   anchor URL. The operator/vrf/reward/owner are in `~/bean/keys-leios/<NAME>/pool-reg.cert`
   (the on-box certs are otherwise **stale** — port 3001, one relay, null metadata —
   so build a fresh cert with the flags above, do not reuse them).

## Verify landing

- Node UTxO reflects the change output within ~2 min: re-run the `query-utxo` above.
- kleioscan tx: `curl -sA curl https://kleioscan.com/api/musashi/txs/<txid>` →
  `block_no` + `deposit:0`.
- kleioscan pool: `curl -sA curl https://kleioscan.com/api/musashi/pools/<poolId>`
  → `metadata_url` + `metadata_hash` set (ticker populates after the async fetch).
  Use `curl` (not a python UA — kleioscan 403s those). Net id is `musashi`.

## History

- 2026-07-16: JAVA7 (`2892ffa4…`, block 55122) and JAVA8 (`79a7a511…`, block
  55134) re-registered with metadata + the two `:3003` relays, both `deposit=0`,
  funded from the BEAN1 frontier. JAVA6 and BEAN10/BEAN0 were already updated at
  epoch 17. This closed the last 2 of 20 zw3rk tickers.
