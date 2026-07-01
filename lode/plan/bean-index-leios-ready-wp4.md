---
type: Plan
title: "Leios-ready bean-index WP4 wire/follower import note"
---

# WP4 Leios Wire/Follower Import Note

Date: 2026-07-01

## Source Refs

- Current implementation branch at the time of this note:
  `c47bb7b2159e93432290b3ec2e63729abaf0b400`
- `leios-m8`: `c0ad37a0115452425a58b9465956a6bfdf89828b`
- `leios-m8-rebased`: `b44d9deea224d8a7eee77a8fb7315152eb6aa346`
- The WP4-relevant prototype files are effectively identical between `leios-m8` and
  `leios-m8-rebased`.

## Current Slice

Implemented now:

- Add provisional Leios N2N mux ids in `MiniProtocolId`:
  - `LEIOS_ANNOUNCE=16`
  - `LEIOS_BLOCK_NOTIFY=17`
  - `LEIOS_FETCH=18`
  - `LEIOS_VOTES=19`
- Admit those ids on N2N bearers in `Mux.N2N_PROTOCOLS`.
- Keep unassigned ids rejected, including the 11..15 gap.
- Keep Leios ingress caps at the existing generous message limit until final protocol-size limits
  are pinned.
- Add current-CIP value/message codecs in `network-protocols/.../leios`:
  - `EndorserBlock`
  - `LeiosVote`
  - `LeiosCertificate`
  - `LeiosAnnounce`
  - `LeiosVotes`
  - `LeiosBlockNotify`
  - `LeiosFetch`
- Add client/server wrappers for the four provisional mini-protocols:
  - announce
  - votes
  - block notify
  - fetch
- Add loopback mux tests over provisional IDs 16..19.
- Add deterministic follower helper pieces for the later live follower:
  - `LeiosBackoffPolicy`
  - `ReplaySafeBlockSource`
- Preserve raw inbound EB CBOR in `EndorserBlock`, including EBs embedded in `LeiosFetch.Block`, so
  EB hashes can be computed over exact wire bytes.
- Add `bean-index/.../leios/LeiosWireAdapter` so protocol values stop at the index boundary.
- Add `LeiosWireAdapterTest` coverage for advertised hash validation, raw EB CBOR preservation,
  tx-reference ordering, stable voter-id keys, and decode-rate validation.
- Add `bean-index/.../leios/LeiosEbFollower` as the dedicated live Leios follower MVP:
  - it uses its own N2N mux connection and strict `Mux.N2N_PROTOCOLS` allow-list,
  - it negotiates handshake independently from canonical chain-sync,
  - it consumes block-notify offers and fetches advertised EBs in bounded batches,
  - it indexes EB rows, tx refs, decode rates, and votes through `LeiosIndex`,
  - it updates follower status, applies retention, and closes the active mux on shutdown.
- Add a real loopback-socket follower regression that drives `LeiosEbFollower.runOnce()` through
  handshake, block-notify, fetch, and votes over mux. This caught the vote-thread shutdown race; the
  follower now lets votes receive `Done` before closing the mux and suppresses expected close-time
  failures only after session shutdown starts.
- Wire the optional follower into `BeanIndexMain.RuntimeLeios` so it starts after APIs are ready and
  closes before the Leios store.
- Introduce the `LeiosFollower` lifecycle boundary so runtime startup/close order can be tested
  without dialing a relay.
- Harden `LeiosFetchClient.blocks` against over-replying peers.
- Bound `LeiosFetchClient` block/tx response waits with a response deadline so a stalled fetch peer
  cannot pin the follower indefinitely.
- Expand mux guard/cap coverage so all provisional Leios ids 16..19 are explicitly accepted/capped.

This slice is intentionally below production Leios compatibility. It locks the current
EB/vote/cert/fetch wire shapes and follower mechanics behind tests without claiming final CIP-0164
wire compatibility.

## Spec Pin On 2026-07-01

Primary sources checked:

- CIP-0164 canonical page:
  `https://cips.cardano.org/cip/CIP-0164`
- Active CIP-0164 update PR:
  `https://github.com/cardano-foundation/CIPs/pull/1213`

Current wire facts:

- CIP-0164 says Leios introduces additional message types for EB reconstruction, voting, and
  equivocation detection, while Praos ChainSync, BlockFetch, and TxSubmission remain mostly
  independent of the Leios overlay.
- The current concrete proposal names four Leios mini-protocols:
  - `LeiosAnnounce`
  - `LeiosVotes`
  - `LeiosBlockNotify`
  - `LeiosFetch`
- The IER table names the minimum message surface to support:
  - `MsgLeiosAnnounceRequestNext(N)`
  - `MsgLeiosBlockAnnouncement(slot, ebHash, blockHeight)`
  - `MsgLeiosVotesRequestNext(N)`
  - `MsgLeiosVote(vote)`
  - `MsgLeiosBlockNotifyRequestNext(N)`
  - `MsgLeiosBlockOffer(slot, ebHash, blockHeight)`
  - `MsgLeiosBlockTxsOffer(slot, ebHash, blockHeight)`
  - `MsgLeiosMultiBlockRequest(ebHashes)`
  - `MsgLeiosBlock(eb, txs)`
  - `MsgLeiosNoMoreBlocks`
  - `MsgLeiosBlockTxsRequest(ebHash, txIndexes)`
  - `MsgLeiosBlockTxs(txs)`
- Appendix B currently specifies:
  - `endorser_block = [ transaction_references : omap<hash32, uint16> ]`
  - `leios_vote = [ slot_no, endorser_block_hash, voter_id, vote_signature ]`
  - `leios_certificate = [ slot_no, endorser_block_hash, signers, aggregated_signature ]`
  - ranking-block header/body extensions for `announced_eb`, `announced_eb_size`,
    `certified_eb`, and optional `eb_certificate`.

Instability note:

- PR #1213 is open, marked as a CIP-0164 update, and was confirmed as a valid update on
  2026-06-23. It primarily concerns additive per-transaction Plutus limits, but it proves the CIP is
  still mutable. Therefore production code must keep Leios wire parsing bounded, test-driven, and
  isolated behind the adapter boundary until final node/wire assignments settle.

## Prototype Import Matrix

Kept concepts, rewritten against the new `LeiosIndex`:

- `bean-index/.../leios/LeiosWireAdapter`
- `bean-index/.../leios/LeiosEbFollower`
- `network-protocols/.../leios/LeiosAnnounce*`
- `network-protocols/.../leios/LeiosBlockNotify*`
- `network-protocols/.../leios/LeiosFetch*`
- `network-protocols/.../leios/LeiosVotes*`

Keep concepts, still to decide after upstream pinning:

- `network-protocols/.../leios/FreshestFirstFetchPolicy`

Use only as test fixtures or demos:

- `network-protocols/.../leios/demo/DemoLeiosNotify*`
- `network-protocols/.../leios/demo/DemoLeiosFetch*`
- `network-protocols/.../leios/demo/LeiosRelayStore`
- `node-app/.../leios/LeiosFollowMain`

Discard or replace:

- Prototype `LeiosEbIndex`, `LeiosEbSink`, `EbRecord`, `EbTxRefs`, and `VoteRecord`, because the
  production domain contract is now `LeiosIndex` plus normalized immutable records.
- Prototype on-chain Leios indexes that parse cert internals before final cert CDDL is pinned.

## Completed In This Slice

- Re-pinned the current CIP-0164 wire types used by the staged implementation.
- Added provisional mini-protocol IDs and guarded mux admission.
- Ported bounded protocol records, clients, and servers for announce, block notify, fetch, and
  votes.
- Implemented `LeiosWireAdapter` so raw protocol records stop at the index boundary.
- Implemented `LeiosEbFollower` and runtime startup/shutdown wiring.
- Added focused tests for adapter conversion, follower indexing/dedupe/batching/retention/backoff,
  real `runOnce()` mux loopback, vote-stream failure propagation, shutdown race regression, mux
  id/cap admission, wrong-role vote client rejection, and fetch over-reply/timeout rejection.

## Next Implementation Steps

1. Re-pin CIP-0164 wire types, mini-protocol IDs, and protocol-size limits again before production
   live-follow testing.
2. Add live preview/testnet validation against a Leios-capable relay once the upstream relay/wire is
   available.
3. Revisit fetch policy (`FreshestFirstFetchPolicy` or equivalent) after upstream finalizes EB
   freshness and transaction bitmap semantics.
4. Keep follower status visible through the existing `/leios/status` and `queryLeios/status`
   surfaces during live validation.

## Constraints

- Do not share the canonical chain-sync/block-fetch connection.
- Never fail canonical indexing because EB body fetch or decode fails.
- Record decode rate (`decodedTxs/totalTxs`) best-effort.
- Keep existing `QueryIndex` surfaces canonical-only.
