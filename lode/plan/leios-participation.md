---
type: Plan
title: "Leios testnet participation — from follower to relay, voter, producer"
---

# Leios testnet participation — what's left to *actively* take part

> **Purpose.** bean already **follows + validates** the live Ouroboros Leios testnet
> (`leios-node.play.dev.cardano.org:3001`, magic 164) byte-for-byte, and **relays it over
> loopback**. This doc maps the gap from *following* to *participating* — being a dial-able
> **relay**, a committee **voter**, and a block **producer** — separating what is **bean code**
> (we can write) from what is **owner-gated** (registration/stake) or **freeze-gated** (pre-freeze
> wire formats). Companion to [leios-implementation.md](leios-implementation.md) (the M9.x plan) and
> [../research/leios/testnet-wire.md](../research/leios/testnet-wire.md) (the verified wire).

## Where we are (done, verified)

- **Follow** — handshake (magic 164, N2N v14), RB chain (Dijkstra header parse + block-fetch +
  persist), RB **body** decode (`DijkstraBlock`: 6-segment segwit, `block_body_hash` validated),
  EB body + EB **tx** download (offer-driven), **byte-exact EB hashing**, EB-tx integrity (each tx
  hashes to its EB reference), committee **votes are real BLS12-381 G1** (verified).
- **Relay (loopback-proven)** — `DemoLeiosFetchServer` (mux 19) + `DemoLeiosNotifyServer` (mux 18) +
  `LeiosRelayStore` (store-and-forward, `TxBitmaps` selection) + `LeiosEbFollower` (follow→verify→
  store); the full follow→store→serve chain is proven across two hops (`LeiosRelayChainLoopbackTest`).
- **Crypto** — `BlsVote` (min-sig) hardened: every attacker-supplied point is subgroup-checked +
  identity-rejected before any pairing/aggregation. `make leios-keygen` mints a BLS voting key.
- **Live serving infra (base protocols)** — `RelayServer` already **listens** (`--listen <port>`)
  and serves handshake/chain-sync/block-fetch/keepalive/tx-submission2 responders (`N2nResponders`),
  wired into `FullNodeMain`. The Leios responders are **not** yet in that path.

What bean does **not** yet do: serve the *Leios* mini-protocols on a live inbound link, cast votes,
or forge EBs/RBs. `LeiosVoter`/`EbForge`/`EbCertifier` are library-only — nothing drives them.

## The four levels of participation (cheapest → hardest)

### Level 1 — Live Leios **relay** (diffuse the layer; no stake) — *DONE (bean code)*

The closest real participation: bean accepts an inbound peer and serves the Leios layer it has
followed. **Implemented** (2026-06-18):

1. ✅ The demo Leios responders run on each inbound mux: `RelayServer.leiosRelay(store)` (and the
   `N2nResponders.start(.., LeiosRelayStore)` overload) start `DemoLeiosFetchServer` (mux 19) +
   `DemoLeiosNotifyServer` (mux 18) per connection, backed by a shared `LeiosRelayStore`.
2. ✅ The store is populated from the upstream follow: `LeiosFollowMain` deposits each **byte-exact**
   EB body, its hash-verified tx bodies, and forwarded committee votes into the store as it follows,
   then re-serves them (only material that hashes back to the offered point / EB references).
3. ✅ `LeiosFollowMain --listen <port>` runs the follow + a `RelayServer` over the followed `ChainDb`
   + the live store. `LeiosRelayStore` is multi-peer (per-subscriber notification fan-out, with
   subscription cleanup on disconnect).

Proven by `RelayLeiosTcpTest` — a peer dials the real listening `RelayServer` over TCP, handshakes,
pulls the seeded offers + a forwarded vote over `LeiosNotify`, and fetches the EB (byte-exact hash) +
tx bodies over `LeiosFetch`. The only remaining **external** bit is being dialed: the testnet
topology must list us (owner/operator action; there is no bean code left for Level 1).

### Level 2 — Committee **voter** (cast BLS votes) — *vote-cast + diffusion DONE (bean code); membership/registration gated*

- **bean code — DONE (2026-06-18):** the **vote-cast + diffusion loop**. `LeiosVoteCaster`
  BLS-signs the bound message `slot ‖ eb_hash` ([`LeiosVote.signingMessage`](../../network-protocols/src/main/java/com/zw3rk/bean/network/protocols/leios/LeiosVote.java))
  under the node's voting key and emits a wire `DemoLeiosNotify.Vote` (at most once per EB — no
  equivocation); `LeiosFollowMain --vote-key <dir> --voter-id <n>` casts on each validated EB and
  **diffuses** it over `LeiosNotify` (Level 1's serve side + `store.putVotes`). Proven by
  `LeiosVoteCasterTest` (cast → verifies under our own key → valid G1 point → dedup → slot/EB
  binding) and `LeiosVoteDiffuseTcpTest` (cast → diffuse through a listening `RelayServer` → a
  dialing peer structurally checks **and** fully verifies under our published key).
- **owner-gated:** register bean as an SPO on **magic 164** (cold/VRF/KES + the BLS vote key from
  `make leios-keygen`), fund + delegate stake, and **register the BLS vote key on-chain**. The
  vote-key-registration mechanism is **pre-freeze** — the key unknown (how a pool is bound to its
  BLS voting key; needs Leios-aware cli/cert support on the testnet node).
- **gated — committee membership / `voter_id`:** the live Fait-Accompli `LeiosCommittee` derives
  from the magic-164 **stake distribution**, which bean does not track (it tracks UTxO, not the
  stake/deleg snapshot). `LeiosCommittee.voterId(poolId)` (the algorithm) exists; until the snapshot
  is available, `--voter-id` is supplied explicitly.
- **uncertain (PIN-AT-BUILD, following upstream)** — see `lode/research/leios/testnet-wire.md`
  §"Casting votes": the exact **signing-message preimage**, the BLS **ciphersuite/DST**, and whether
  the vote's `slot` is the EB's slot or the announcing RB's slot are unconfirmed; the prototype relay
  does not expose the committee key registry, so a live vote cannot be verified to reverse them.
  bean follows its working convention; re-pin against the prototype source
  (ouroboros-consensus PR #2074 `LeiosDemoTypes`) + `crypto-benchmarks.rs` at the freeze.

### Level 3 — Block **producer** (forge EBs/RBs) — *EB forge DONE (bean code); RB embed freeze- + stake-gated*

- **bean code — DONE (2026-06-18):** forge an EB on the **live demo wire** + serve it.
  `LeiosEbProducer.forge(txs, slot, budget)` packs tx bodies (mempool order, byte budget) into a
  byte-exact demo EB — each reference `(Blake2b256(tx), size)`, the convention the follower verifies
  — and `forgeInto(store, …)` deposits it into a `LeiosRelayStore` so it is announced
  (`BlockOffer`/`BlockTxsOffer`) and served (EB body + tx bodies over `LeiosFetch`). Producer ↔
  follower agree on the EB hash byte-exact (`LeiosEbProducerTest`). The vote-aggregation half of a
  certificate (`EbCertifier`/`EbCertVerifier`) and the CIP-faithful `EbForge` (`EndorserBlock`) are
  also built + tested.
- **gated — RB embed:** putting the EB *on-chain* needs VRF leader election + KES-signing the
  Dijkstra RB header on magic 164 (Praos-shaped → reuses bean's path) **and** writing the RB's
  `announced_eb` (segment `[eb_hash, eb_size]`, **observed** — bean decodes it live) and
  `certificate` segments. The `certificate` format is **pre-freeze** — every sampled RB carried a
  *null*/`trustNoVerify` cert, so the non-null encoding is unobserved. Plus registered stake large
  enough to be VRF-elected. `EbCertifier` can aggregate votes into a certificate but cannot run
  against the live prototype (no committee key registry to verify the votes).

### Level 4 — *Validating* participant (apply EB txs to ledger) — *decode + state-transition DONE (bean code); validation + starting state gated*

- **bean code — DONE (2026-06-18):** bean **reads + applies** the EB layer's transactions.
  `LeiosEbTx.inspect` decodes each fetched EB transaction — they are **standalone Conway txs**
  (`serialize' tx`), so bean's `ConwayTx.decodeTransaction` handles them (Dijkstra tx = Conway +
  Leios additions) — surfacing inputs/outputs/fee/txid; the live follower now reports them
  (`⊢ EB txs decoded: n/n (… in, … out, … fees)`). `LeiosEbTx.COIN_UTXO_APPLIER` is the concrete
  `LeiosEbApplicator.TxApplier` the generic applicator was built to accept, so
  `LeiosEbApplicator.applyEb` (with its work-reuse set + dual-state pick) runs the phase-1 **UTXO
  state transition** (consume inputs, produce outputs) on real decoded txs — `LeiosEbTxTest`.
- **gated — validation:** full phase-1 *validation* — witnesses, fees, value conservation, the full
  `UtxoEntry` (multi-asset, datum, reference scripts) — is the byte-exact **Dijkstra validator**
  (`ledger-dijkstra`), CDDL-freeze-gated. `LeiosEbApplicator`'s generic shape means this drops in as
  the `TxApplier` without a rewrite.
- **gated — starting state:** applying *live* EBs needs a **magic-164 ledger snapshot** — none
  exists (the prototype is a fresh Dijkstra-genesis network, not the Conway-snapshot path bean
  bootstraps from). So the apply is demonstrated against a synthetic UTxO; the live apply is one
  wiring step from the two gated pieces. Not required to relay or to vote on the `trustNoVerify`
  prototype.

## The gates, summarised

| Capability | bean code | owner-gated | freeze-gated |
|---|---|---|---|
| **Relay** (Level 1) | ✅ done — servers+store wired into `RelayServer`/follower (`--listen`) | be dialed (topology) | — |
| **Vote** (Level 2) | ✅ done — cast (`LeiosVoteCaster`) + diffuse (`--vote-key`); committee snapshot for real `voter_id` still gated | SPO + stake + vote-key registration on magic 164 | vote-key registration cert format + vote signing-message/ciphersuite |
| **Produce** (Level 3) | ✅ EB forge + serve done (`LeiosEbProducer`); cert aggregation (`EbCertifier`) ready; RB header/embed wiring pending | stake to be VRF-elected | RB `certificate` write format (announced_eb observed) |
| **Validate** (Level 4) | ✅ decode (`LeiosEbTx.inspect`) + UTXO state-transition apply (`COIN_UTXO_APPLIER`) done | — | magic-164 ledger snapshot (starting state) + Dijkstra validator (full validation) |

**Bottom line:** the bean-code, freeze-independent parts of **all four levels** are **done**: a
dial-able relay (L1), vote-cast + diffusion (L2), EB forge + serve (L3), and EB-tx decode + the
UTXO state-transition apply (L4) — plus the certificate aggregation machinery (`EbCertifier`) ready
for the freeze. What remains is external, not bean code: real committee membership (the magic-164
stake snapshot, for both `voter_id` and VRF election), on-chain key/cert registration, the unobserved
RB `certificate` write format, the Dijkstra validator for full phase-1 validation, and a magic-164
ledger snapshot to apply live EBs against. Each is gated on operator action or the CDDL/ciphersuite
freeze.
