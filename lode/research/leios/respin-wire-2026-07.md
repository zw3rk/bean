---
type: Research
title: "Musashi respin (2026-07-01) — the w27/w28 prototype wire: votes, certs, RB format"
---

# Musashi respin wire (prototype-2026w27/w28) — what changed and what bean must emit

> **Source pins.** `IntersectMBO/ouroboros-consensus` branch `leios-prototype` tip
> `e013c2003613af1bf675350572fa0b6752ae56ea` ("Leios prototype-2026w27 fixes (#2113)", 2026-07-10);
> `cardano-ledger @ 9edd1c664054803348e5f9edfa13529e4e844284` (the cabal.project pin);
> `cardano-base` master pkg `cardano-crypto-leios`; `ouroboros-network @ 4b3ab7664`. Live chain:
> systemStart 2026-07-01T00:00:00Z, magic 164, 1s slots, epoch 86400, k=432, `MinNodeVersion
> "11.1.0-prototype-2026w27"`; current release `prototype-2026w28` (2026-07-10). The respin PRs:
> #2086 (vote/certify over the announcing RbHash, 06-29), #2068 (real cert aggregation+validation,
> 07-03), #2039 (vote signing + committee), #2104/#2108/#2112–#2115 (fixes).
> Supersedes the pre-respin sections of [testnet-wire.md](testnet-wire.md) (vote shape, cert
> "trustNoVerify", 6-segment segwit body, 10-field header). Empirical cross-check pass: see
> §Reconciliation at the bottom.

## Vote (LeiosNotify mux 18, msg key 4)

- **Wire:** `leios_vote = [announcing_rb_hash: bytes32, voter_id: word16, signature: bytes48]`
  (`LeiosDemoTypes.hs:694-733`). No slot, no eb_hash — votes bind the **announcing RB header
  hash** (PR #2086).
- **Preimage** (SignableRepresentation RbHash): **34 bytes `0x58 0x20 ‖ rb_header_hash(32)`** —
  the CBOR bytes-encoding of the 32-byte Blake2b-256 header hash (`LeiosDemoTypes.hs:161-164`).
- **Crypto:** `BLS12381MinSigDSIGN` — sig 48B G1, vkey 96B G2; DST
  `BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_`, **no augmentation** (`Cardano.Crypto.Leios:107-118`).
  Unchanged from pre-respin; bean's `BlsVote` DST + key derivation remain byte-correct.
- **Vote key (unchanged, upstream FIXME):** sk = pool-id(28B blake2b224) ‖ 4 zero bytes, read BE,
  reduced mod r (`Ledger.hs:1002-1025`, blst `blst_scalar_from_be_bytes`). No on-chain key
  registration exists — hence KleioScan `bls_key: null` for every pool.
- **Timing** (`LeiosVoting.hs:84-91,137-139,205-223`): vote window
  `[announceSlot+3, announceSlot+7]` (`lHdrWaitSlots=3`, `lVoteWindowSlots=4`); vote **only when
  the node's currently selected tip IS the announcing RB**; only after the full EB closure is
  acquired (`AcquiredEbTxs`). One vote per rbHash.
- **Receipt/validation:** resolve voter_id on the committee; `verifyDSIGN` over the 34B preimage.
  Invalid votes are dropped (traced), not fatal.
- LeiosNotify msg keys unchanged: 0 req-next, 1 announcement (type now `()`, never sent —
  announcements ride ChainSync headers), 2 block-offer `[2, point, word32 size]`, 3 txs-offer,
  **4 votes `[4, [* vote]]`** (server sends singletons; codec permits lists), 5 done.
  LeiosFetch (19) keys unchanged (0/1/2/3, done 9).

## Committee + quorum

- **Everyone-votes** (no Fait-Accompli, no σ_c): committee = the epoch's `nesPd` pool stake
  distribution (the Praos σ source), one seat per pool, weight normalized to Σ=1
  (`mkCommitteeEveryoneVotes`, `LeiosDemoTypes.hs:680-689`; `Ledger.hs:1004-1017`).
- **voter_id = index in the committee vector sorted ASCENDING by normalized weight**
  (`sortOn voterWeight`), ties keep `Map.toList` order = **ascending pool key-hash**; duplicate
  vkeys dropped (`nubBy`, first wins). Word16; explorer `committee_seat` is this integer.
- Committee is recomputed from the current ledger state at vote time AND at CertRB apply time;
  epoch-boundary mismatch is an acknowledged upstream TODO.
- **Quorum τ = 3/4 by WEIGHT** (`minCertificationThreshold = 3 % 4`): Σ(signers' normalized
  weights) ≥ 3/4 (`verifyLeiosCert`, `Cardano.Crypto.Leios:360-401`).

## Certificate (real now — trustNoVerify is gone)

- **On-chain CDDL** (`eras/dijkstra/impl/cddl/data/dijkstra.cddl:897-904`):
  `leios_certificate = [signers: bytes, aggregated_signature: bytes .size 48]`.
- `signers` bitfield: **exactly ⌈committeeSize/8⌉ bytes, MSB-first** — voter i ↔ bit `7-(i mod 8)`
  of byte `i div 8`; any other length ⇒ `MalformedSigners` reject.
- `aggregated_signature`: plain G1 point-sum of the 48B vote sigs; verify = aggregate the set-bit
  voters' G2 vkeys, one pairing over the same 34B preimage + the 3/4 weight check. Assembled
  automatically when a node's tally crosses 3/4 (`LeiosVoteState.hs:118-136`, memoized).

## RB format (CHANGED at the respin — the forge-side landing blocker)

- **Header body = 12 fields**: the 10 Praos fields + field 10 `leios_certified: bool` + field 11
  `leios_announcement: [announced_eb: hash32, announced_eb_size: uint32] / nil`
  (CDDL 52-66; `Praos/Header.hs:217-289` accepts len 10 or 12). KES still signs
  `serialize'(pvMajor, header_body)` over whatever length was encoded. Upstream always forges
  12-field for Dijkstra. Absent slots are CBOR nil (0xf6).
- **Block body = 4-element NON-SEGWIT array** (CDDL 102-113, decoder enforces exactly 4):
  `[ invalid_transactions/ nil, transactions: [* transaction], leios_certificate/ nil,
  peras_certificate/ nil ]`, `transaction = [body, witness_set, aux/ nil]` (whole txs; no
  is_valid segregation; `invalid_transactions = nonempty_set<uint .size 2>`).
- **`block_body_hash` = Blake2b256(raw block-body CBOR bytes)** (MemoBytes) — NOT the Conway
  segwit merkle-triple (the CDDL comment saying "merkle triple root" is stale).
- ⇒ **bean's pre-respin 6-segment segwit Dijkstra forge emits blocks w27+ nodes cannot decode —
  the root cause of every bean RB orphaning on the respun net.** (bean's FOLLOW side already
  decodes the new shape: `BlockView.isNonSegregatedDijkstra` / `NonSegregatedBlockBody`.)

## The certify rule (linear, one-shot, opportunistic)

1. Only the **direct child** of the announcing RB can certify — the pending announcement lives in
   `PraosState` and is overwritten by every applied header; the apply path takes the CertRB's
   **parent hash** as the vote/cert message.
2. Forge-time `decideCertify`: parent announced ∧ `currentSlot − parentSlot > 10`
   (`minCertificationGap`, forge-side policy) ∧ EB closure held ∧ 3/4 cert assembled →
   **embed cert + set header flag + suppress own announcement + EMPTY tx list** (a certifying RB
   carries no txs on the wire). Else: no cert; **announce only when the mempool OVERFLOWS the RB
   body capacity** (`mkAndStoreEb` forges iff `fbEbTxs` non-empty). Cert XOR announce as of w28;
   open PR #2105 (draft, active 07-14) will allow both.
   **Packing (2026-07-15 delta pass, NodeKernel.hs:885-931 + Forge.hs:129-253):** an ANNOUNCING
   RB carries a FULL normal tx body — `rbTxs = take(rbCap)` of the mempool snapshot; the EB
   carries ONLY the overflow `drop(len rbTxs)(take(rbCap⊕ebCap))` — disjoint sets, same snapshot,
   mempool order; ebCap = 12,000,000-byte closure / 13,888 txs (`maxTxsPerEb`); the EB
   point/body/closure persist locally BEFORE the header diffuses. Only a CERTIFYING RB is empty
   — this resolves the ~87KB/436-tx announcing blocks on the explorer as normal behavior.
   **Apply timing:** an announcing RB's body txs validate/apply normally; the EB's txs enter the
   ledger ONLY when the direct-child CertRB applies — closure applied WITHOUT validation
   (`ValidateNone`) onto the UNTICKED parent state, then the empty CertRB `tickThenApply`s
   (Forker.hs:707-718; Dijkstra Leios.hs:84-168). A never-certified EB never reaches the ledger.
   A CertRB whose closure is missing PARKS (apply-as-empty was upstream bug #2114, fixed at pin).
   Prototype leios mempool capacity: `leiosMempoolSize = 24,090,112` B.
3. **A cert-less RB is ALWAYS VALID** — no ledger/consensus rule rejects a block for not
   certifying. Certification is opportunistic throughput, not validity. (`next_has_cert` on the
   explorer is descriptive.)
4. A cert-carrying RB with a bad cert is rejected (hard error upstream); its EB closure txs are
   applied (ValidateNone) before the empty-bodied CertRB; a CertRB whose closure a peer lacks is
   parked in the VolatileDB until the closure arrives.

## EB encoding (unchanged, load-bearing)

EB = CBOR map `{txHash(bytes32) => txSize(word32 FIXED 4-byte 0x1A)}`; `eb_hash =
Blake2b256(re-encoded EB bytes)` — receivers re-encode and hard-error on mismatch; announced
`eb_size` = the structured formula `leiosEbBytesSize` (map-len minimal-int + Σ(34 +
minimal-int(size))), not `len(bytes)`. Caps: `maxMsgLeiosBlockBytesSize = 500_000`,
`leiosEBMaxSize = 512_000`.

## Handshake

N2N versions 14/15/16 supported; **the 5-element versionData is v16's `perasSupport: bool`**
(Peras, not Leios; `Cardano/Network/NodeToNode/Version.hs`, codec appends the bool iff ≥ v16;
negotiation takes min). bean's arity-tolerant decode (master `ae70b0c56`) is correct; bean may
keep negotiating v14, or later speak v16 by appending `false`.

## What bean must change (implementation map, worktree feat/leios-production-voting)

1. **Forge (P0 — makes our RBs land):** 12-field header default on leios (mechanism exists:
   `BlockForge.headerBodyV2` / `--leios-header-mode`) + 4-element non-segwit body +
   `Blake2b256(raw body bytes)` body hash.
2. **Vote (P0 — the goal):** `DemoLeiosNotify.Vote` → `[rbHash, voterId, sig48]`;
   `LeiosVoteCaster` preimage → `0x5820‖rbHash`; cast when selected tip == announcer, window
   +3..+7, closure acquired; committee weight-ascending + pool-id ties + vkey dedup.
3. **Cert (P1):** `[bitfield, 48B aggregate]` encode/aggregate/verify at 3/4 weight; forge
   embeds per the one-shot rule (child-of-announcer, gap>10, flag, EMPTY txs).
4. Params: `lHdrWait=3`, `voteWindow=4`, `minCertificationGap=10`, τ=3/4 (replace
   `devnetLeiosParams()`'s stale values for magic-164).

## UNCONFIRMED (from the source pass)

- Exact release the IOG bootstrap relay runs (≥w27 required; w28 latest).
- Header-flag ↔ body-cert consistency validation (treat the flag as must-be-truthful).
- Vote batching >1 per MsgLeiosVotes in practice (accept lists, send singletons).
- The respun chain's Dijkstra HF epoch (fork via update proposal presumably).

## Reconciliation (rule 11) — empirical pass, 2026-07-14 ~14:40Z

Independent live-data pass (1,200 explorer blocks / 1,184 consecutive pairs, 19 cert details,
53-pool seat map, read-only darwin-2 + a live LeiosNotify wire probe against two relays).
**No contradictions with the source pins.** Confirmed: `next_has_cert(N)` ⟺
`has_leios_cert(N+1)` exactly (71/71 and 1113/1113); every cert block is the direct child of the
announcer, announces nothing itself, and has `size=60` (empty tx body on the wire — the
explorer's `tx_count` on cert blocks is the certified EB's count); certs are optional (453/524
announcing blocks not followed by one); seats ascend by stake; sig always 48B compressed G1;
`bls_key` null for all 53 pools; systemStart/epoch/slot arithmetic exact.

**New empirical facts:**
- **Committee (epoch 13): 41 seats (contiguous 0..40) over 53 pools; only stake>0 pools are
  seated. OUR 12 staked pools hold seats 4–15** (2.46% each, ≈29.5% total weight); our 8
  zero-stake pools (BEAN1/7/10, JAVA1/3/6/7/8) are unseated. `certs_signed=null` for all ours.
- **Every sampled cert bitfield is 5 bytes (40 bits) — and the LAST CERT ON CHAIN is block
  48899, 2026-07-13T23:46:20Z, 14 min before the epoch-13 rotation.** Zero certs in ~670
  epoch-13 blocks; zero votes observed on the live LeiosNotify wire (two relays, 150–300s
  probes) despite EB offers flowing. Historic participation: only 25/41 seats ever signed
  (≈65.4% of stake; >60%-participation core ≈47.9%).
- **Working theory (consistent, causality UNCONFIRMED):** at epoch 13 the committee grew to 41
  (bitfield must now be 6 bytes) and our never-voting ≈29.5% entered the weight denominator —
  the remaining active voters (~53%) can no longer reach τ=3/4, so certification is DEAD
  net-wide. bean voting with seats 4–15 restores reachable quorum (≈82%). This is the concrete
  mechanism behind "our stake degraded the testnet".
- Observed chain density 0.026–0.043 vs f=0.05 (much third-party stake has expired opcerts).
- Empirical gap: the new `[rbHash, voterId, sig48]` vote shape could not be captured live (zero
  votes flowing) — it rests on the source pin alone (deployed-release branch tip `e013c2003`).
