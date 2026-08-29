# Certified endorser blocks carry phase-1-invalid transactions on magic-164

**To:** ouroboros-leios / ouroboros-consensus-leios maintainers
**From:** Moritz Angermann <moritz@zw3rk.com>, zw3rk pte. ltd. (cardano-bean node)
**Date:** 2026-08-29
**Network:** magic-164 "musashi" (Leios testnet, Dijkstra era, 1 s slots)
**Severity:** high (protocol safety on the deployed prototype; testnet only, no production exposure)

## Summary

On magic-164, endorser blocks (EBs) are being **certified and adopted on-chain while carrying
transactions that fail phase-1 (Shelley `UTXOW`) validation** — specifically transactions that
spend a key-locked UTxO without a witness from that key. An independent Cardano node
implementation (cardano-bean) rejects these transactions and enters a standing Gate-B
disagreement; the rest of the network certifies them via a ~3/4-weight vote quorum.

The mechanism is in the prototype's design, not an implementation slip: **no phase-1 validation
exists on the vote path or the apply path.** A vote attests that a closure is *available*, not
that it is *valid*, and CertRB application folds the closure with `ValidateNone`. The only
phase-1 gate in the pipeline is mempool admission on whichever node first accepted the tx; a tx
that bypasses or predates that gate is never re-checked.

## Evidence — one worked transaction

Transaction `beba64bbec6daeab97b7c6bad00b3cdf8ca1e95688e24b95176646b2cde87caf`, certified in EB
`c8f3cbb3169f…` (announce slot 1850602), on-chain in the certifying ranking block at index 0.
Extracted read-only from the producer's closure store; txid recomputed from body bytes.

```
body
  input     9e80470113…c1256310 #1        -> parent output #1, locked by key 318277a2…
  output #0 base 00|ea47f1e3…|6bc0a694…            1_000_000_000   (to the signing key)
  output #1 enterprise 60|318277a2…       28_717_892_717_017_240   (change, to the input's owner)
  fee       250_000
  value conservation: exact (out0 + out1 + fee == parent out#1)
witness set — ONE vkey witness
  vkey    c6f8c10edf70…debeebb1
  keyhash ea47f1e3…   (= blake2b-224 of that vkey)   != 318277a2…
  sig     30fb5c74…   valid Ed25519 over the txid (independent RFC-8032 check)
```

The signature is genuine — the transaction is signed correctly by the **wrong** key. The spent
input resolves to parent transaction `9e80…6310` output #1, an enterprise address key-locked by
`318277a2…`. Spending it requires a witness from `318277a2…`; the tx supplies only `ea47f1e3…`.
Cross-checked independently via KleioScan: the input address bech32-decodes to `60|318277a2…`,
byte-identical to bean's view. The same defect recurs in the parent step (`b4e18a7e…#1`), so two
recorded disagreements share one root cause.

`318277a2…` **holds its own key** — vkey `6b09a7b2…` (hashing to `318277a2…`) signs other
transactions already on this chain, including a pool registration. The invalid transactions read
as a funding/load-generator tool signing a self-move with the *destination* key instead of the
*input* key. They surface roughly once every few hours, i.e. systematically, not opportunistically.

## Mechanism (source references)

Verified twice: against a locally pinned `ouroboros-consensus-leios` revision `6dc84b8`
(2026-08-09) and against `origin/leios-prototype` at `6a9999d` (2026-08-28). The cited code is
identical in both; the two revisions are on diverged lineages, so the mechanism spans the window
in which these disagreements occurred. **Not established:** which revision the magic-164 nodes
actually run.

- **Vote path** — a voter votes once the closure is *acquired* (downloaded, tip matches the
  announcing block, inside the window). No phase-1 validation anywhere in the vote path.
- **Apply path** — `Forker.hs`: CertRB application folds the closure onto an unticked ledger
  state *without validation* (`ValidateNone`), with the comment: "The closure has already been
  individually validated when each tx was inserted into the LeiosDb, so we trust it here."
- **Consequence** — the "validated when inserted into the LeiosDb" assumption is the sole gate,
  and it is bypassable/pre-dateable. When it is missed, every honest node certifies *availability*
  and an invalid transaction rides the quorum onto the chain.

## Impact — theft vector analysis

The shape is a textbook unauthorized spend: a transaction consuming a UTxO whose key the author
does not hold, paying value to a key the author *does* hold, certified and applied. The apply
path (`ValidateNone`) would not stop a deliberately crafted version that directs the *entire*
input to an attacker rather than skimming and returning change.

**What is proven:** the network certifies phase-1-invalid (missing-witness) transactions, and the
apply path does not revalidate. **What is not proven:** an actual adversarial theft. The observed
instances are the funding generator's own wrong-key self-moves within one operator's control, not
an external party spending a victim's funds. The vector is real and would be exploitable by a
genuine adversary; the demonstrated instance is a bug, not an attack.

This is testnet ada with no economic value, and Leios is not on mainnet — so there is no
production exposure today. The finding is about the prototype's safety model before any such
deployment.

## Recommendation

Re-establish a phase-1 gate that a transaction cannot bypass on its way into a certified closure.
Candidate points, in increasing cost:

1. **Vote-time validation** — a voter validates the acquired closure against the ledger state it
   would extend before voting. Closes the gap at the quorum, where trust is actually conferred.
2. **Apply-time validation** — replace `ValidateNone` on the CertRB fold with real validation,
   failing closed on an invalid closure. Safest, most expensive; also changes the "certificate
   wins" contract and needs a defined behaviour when a *certified* closure is invalid.
3. **Insertion-time hardening** — ensure every path that inserts a tx into the LeiosDb (not only
   mempool admission) runs phase-1, so the existing `ValidateNone` assumption actually holds.

cardano-bean already performs phase-1 on the closure (Gate B) and detects these; it runs in
MONITOR on magic-164 so it follows the chain rather than parking. We are happy to supply the raw
closure bytes, the extraction tooling, and additional instances on request.

## What we did NOT do

No exploit was constructed or submitted. No transaction was crafted to spend any address we do
not control. This is analysis of observed on-chain data only.
