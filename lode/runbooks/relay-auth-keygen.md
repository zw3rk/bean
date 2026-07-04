---
type: Runbook
title: "Runbook — create the relay-auth key + cert (topology i, option 1) (#58)"
---

# Runbook — create the relay-auth key + cert (#58)

The topology-(i) relay authenticates a dialing producer with **option (1)**: a dedicated relay-auth
Ed25519 key, **certified offline by the pool cold key** (see
[light-relay-roadmap.md](../plan/light-relay-roadmap.md) W1.2). This runbook is the one-time
ceremony to create that credential.

**Key facts (read once):**
- The relay-auth key is a **dedicated** key — *not* a pool's block-signing (KES) key. A multi-pool
  node (BEAN1–10 / JAVA0–9) uses **one** relay-auth credential for all its relays; you pick **one**
  pool's cold key to authorize it.
- The pool **cold key stays OFFLINE** — this ceremony is the only thing that touches it, and it runs
  on the air-gapped machine where the cold key lives.
- The relay holds only **public** material (`--pool-cold-vkey`). The producer holds the relay-auth
  **secret** (a hot key). Rotation re-mints with a higher counter and needs **no relay redeploy**.
- Relay-auth certs are **network-bound and expiring**. Re-mint before expiry; bump the counter on
  every rotation.

## Prerequisites

- The pool **cold signing key** file (`cold.skey` / `node.skey`, cardano text-envelope
  `StakePoolSigningKey_ed25519`) on an **offline** machine — a non-extended Ed25519 key. Choose ONE
  pool for the whole node.
- The bean build available on that machine (`nix develop`).

## Step 1 — mint the credential (OFFLINE)

On the air-gapped machine where `cold.skey` lives:

```sh
nix develop -c gradle :node-app:relayAuthKeygen -PkeygenArgs="/path/to/cold.skey 2 0 30" > relay-auth.out
```

`2` is Preview network magic, `0` is the **counter** (start at 0; bump on each rotation), and `30`
is the cert TTL in days. The tool reads the cold key **from the file** (so the secret never appears
on the command line / in `ps` / shell history), mints a fresh relay-auth key, and the cold key signs
the cert. It prints:

```
relay-auth-secret-hex <hex>   # the producer's relay-auth secret (KEEP SECRET)
relay-auth-cert-hex   <hex>   # the cold-signed cert (presented over the wire)
pool-cold-vkey-hex    <hex>   # the relay's --pool-cold-vkey (public)
relay-auth-vkey-hex   <hex>   # informational (the relay-auth public key)
relay-auth-network    <n>
relay-auth-counter    <n>
relay-auth-expires-at <epoch-seconds>
```

(`relayAuthKeygen` also accepts a file holding the raw 64-hex seed, with or without the `5820` CBOR
prefix, if you have already extracted it.)

## Step 2 — split the artifacts into files

```sh
grep '^relay-auth-secret-hex' relay-auth.out | awk '{print $2}' > relay-auth.skey   # SECRET
grep '^relay-auth-cert-hex'   relay-auth.out | awk '{print $2}' > relay-auth.cert
grep '^pool-cold-vkey-hex'    relay-auth.out | awk '{print $2}'                      # → relay config
chmod 600 relay-auth.skey
shred -u relay-auth.out                                                              # wipe the combined dump
```

## Step 3 — deploy

- **Producer** (the full node) — copy `relay-auth.skey` + `relay-auth.cert` over a **secure** channel
  (`scp`, an encrypted bundle); never commit them:
  ```sh
  nix develop -c gradle :node-app:fullNode -PfullNodeArgs="--network preview \
    --relay relay1.example:3001,relay2.example:3001 \
    --relay-auth-skey keys/relay-auth.skey --relay-auth-cert keys/relay-auth.cert"
  ```
- **Relay(s)** — only the public cold vkey:
  ```sh
  nix develop -c make relay RELAY_ARGS="--network preview --upstream-listen 3001 \
    --pool-cold-vkey <pool-cold-vkey-hex>"     # (or: gradle :node-app:relay -PrelayArgs="...")
  ```

## Step 4 — verify

- Relay log on a genuine dial-in: `🔗 relay: authenticated producer dialed in (<ip>) — following`.
- An impostor (cert not signed by the configured pool cold key) is dropped:
  `🛑 relay: upstream <ip> failed auth (not our pool's producer) — dropped`.
- The producer logs `📤 topology (i): dialing relay <host:port> — serving our chain`.

## Rotation (no relay redeploy)

If the relay-auth secret is compromised or on a schedule:

1. Re-run **Step 1** with `counter = previous + 1` (same cold key, offline) and a fresh TTL.
2. Replace the producer's `relay-auth.skey` + `relay-auth.cert`; restart (or it reconnects).
3. **The relays need no change** — they verify the new cert against the same stable
   `--pool-cold-vkey`. (KES evolution never touches this; the relay-auth key is separate.)

To force old credentials off immediately, set a relay-side counter floor before restarting the
relay:

```sh
JAVA_TOOL_OPTIONS="-Dbean.relayAuth.minCounter=1" nix develop -c make relay RELAY_ARGS="..."
```

To revoke a leaked relay-auth vkey without changing the cold vkey, set a comma/space-separated
denylist:

```sh
JAVA_TOOL_OPTIONS="-Dbean.relayAuth.revokedAuthVKeys=<relay-auth-vkey-hex>" \
  nix develop -c make relay RELAY_ARGS="..."
```

Environment variable aliases are also accepted:
`BEAN_RELAY_AUTH_MIN_COUNTER` and `BEAN_RELAY_AUTH_REVOKED_VKEYS`.

## Security checklist

- [ ] The ceremony ran on an **offline** machine; the cold key never went online.
- [ ] `relay-auth.skey` is `chmod 600`, transferred over a secure channel, and **not** in git.
- [ ] The combined `relay-auth.out` dump was wiped (`shred`).
- [ ] The relay config carries only `--pool-cold-vkey` (public) — no secret.
- [ ] Counter bumped on rotation (monotonic, like an op-cert counter).
- [ ] The relay-auth cert expiry is on the rotation calendar before `relay-auth-expires-at`.
- [ ] If a key is compromised, relays are restarted with a raised min counter or the revoked vkey
      denylist.

> **Multi-pool / per-relay note.** One credential authenticates the whole multi-pool node; the relay
> mirrors the *whole chain* (all pools' blocks), so one pool's authorization suffices. To pin
> *different* relays to *different* pools, a per-relay credential map is an open extension
> ([light-relay-roadmap.md](../plan/light-relay-roadmap.md) W1.5).
