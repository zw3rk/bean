# Design: bean as a first-class participant in the Leios EB offer graph

Status: DESIGN ONLY — no production code. For review, then handoff to an implementer.
Worktree: `bean-leios-telemetry`, branch `work/leios-telemetry`, HEAD `dbc3142a7`.
Upstream contract as verified by the owner at
`ouroboros-consensus@1820edf5e496fbec5aa230a8bee56397c76f474b`
(announcement ≠ offer; `offerings` has exactly three writers: an explicit
`MsgLeiosBlockOffer`, a closure offer, a ChainSync roll-forward of a CertRB header;
`AcquiredEb` fires on body INSERT and drives the notify pump — `NodeToNode.hs:643-644`,
`LeiosDemoDb/Common.hs:78-80`).

---

## 0. Executive summary

Three findings, then the design.

**F1 — bean already offers, at the correct choke point, on every insert.**
`LeiosRelayStore.putEb` appends a `BlockOffer` to the shared notification log on every
EB body insert, and `putTxs` appends a `BlockTxsOffer` on every completed closure
(`LeiosRelayStore.java:184-220`). Every acquisition path funnels through these two
methods — the standing-link fetch (`LeiosEbFollower.java:1084`, `:1125`), the ladder /
racing throwaway dials (`LeiosEbFollower.java:944`, `:1254`), the targeted CertRB
backstop (same `fetchClosureOutcome` path), and the self-forged mirror
(`LeiosProducerService.java:3338-3357`). This exactly mirrors upstream's
`AcquiredEb → offer` semantics. **Section 3a of the request is therefore not about a
missing insertion hook — it is about which links carry a subscriber** (§2.2, D5).

**F2 — bean's offer intake has in-degree ONE.** The only place bean *consumes* offers
is the single standing notify connection (`leios-eb-fetch`, `FullNodeMain.java:2794-2820`
→ `LeiosEbFollower.followIntoImpl`, `LeiosEbFollower.java:1076-1151`). Offers arriving
there ARE acted on correctly (fetch-on-offer, ladder stand-down). But bean subscribes to
nobody else, so 12 of the 13 ring peers can hold an EB, offer it to *their* subscribers,
and bean never hears. This — not a missing "use the offer" branch — is why the ladder is
blind: there is almost no offer information to use. A Haskell node runs the LeiosNotify
client against **every** upstream peer; bean runs it against one.

**F3 — bean records no positive per-(point, peer) provenance.** The ladder ring is
resolved once at boot from `--target`/`--peers`/`-Dcardano.bean.leios.closure.peers`
(`LeiosClosureSourceResolver.java:65-141`) and carries no offer knowledge. The only
per-(point, peer) record in the codebase is *negative*: `AbsentMemory` — who answered
`EB_ABSENT` (`LeiosClosureSources.java:341-371`). The central missing datum is confirmed.

**The design in one sentence:** subscribe to the notify stream of every ring peer
(cheap, notify-only intake links), record who offered what in a small bounded
**offer book**, let an offer *event* trigger and *aim* the closure fetch at the peer
that provably holds it, keep the announcement as awareness + accounting + a demoted
blind fallback, and give the relay swarm the same shared-log-with-cursors offer
mechanism bean already uses in-node — which dissolves the queue-per-subscriber
objection that blocked it.

---

## 1. Ground truth — what runs today, with evidence

### 1.1 Offer emission (already contract-shaped)

- `LeiosRelayStore.putEb(point, eb)` — stores the body and appends
  `DemoLeiosNotify.BlockOffer(point, totalTxBytes)` to the append-only notification
  log, under the store monitor so a new subscriber's seed and cursor are one snapshot
  (`LeiosRelayStore.java:184-197`).
- `LeiosRelayStore.putTxs(point, txs)` — stores the closure in reference order and
  appends `BlockTxsOffer(point)` (`LeiosRelayStore.java:203-220`).
- Fan-out is a **shared append-only linked log with one cursor per subscriber**
  (`NotificationNode`, `LeiosRelayStore.java:116-147`; `Subscription`,
  `:704-747`). No per-subscriber queue exists; memory is O(1) per subscriber and the
  log is GC'd behind the slowest live cursor. A fresh subscription is seeded with at
  most `SEED_OFFER_EBS = 32` offers (`:88-102`, `:605-620`).
- Producers mirror each forged EB into this store: `mirrorForgedEbToDemo`
  (`LeiosProducerService.java:3338-3357`, called from the forge tick at `:2213` and
  `:2739`), so a forged EB produces the same offers as a fetched one.

Nit found while tracing (worth fixing in passing, not load-bearing): `putEb` appends a
`BlockOffer` even when the point was already held — the dedup guards only `ebOrder`
(`LeiosRelayStore.java:186-194`). Most callers pre-check
(`LeiosEbFollower.java:943-945`), but the standing-link `BlockOffer` branch does not
(`:1084`). With racing fetchers this re-broadcasts duplicate offers downstream. One-line
dedup at the choke point (append only when `ebs.put(...) == null`).

### 1.2 Offer serving, per link (the answer to "which peers get an offer")

| Link | Direction | Notify served? | Content | Evidence |
|---|---|---|---|---|
| Inbound peers on `--listen` | they dial us | **YES, always** (when `relay != null` on the demo wire) | Full layer: 32-offer seed + live offers + votes (mux 18), bodies/txs (mux 19) | `FullNodeMain.java:2831-2841` (`relay.leiosRelay(demoLeiosStore)`); `RelayServer.java:1073-1100` |
| Standing EB link (we dial `--target` / rotation ring) | we dial | Only with `-Dcardano.bean.leios.eb.serveUpstream=true` (default OFF) | Full store, duplex handshake `initiatorOnly=false` | `LeiosEbFollower.java:203` (flag), `:449-451` (handshake bit), `:468-471` + `:630-705` (`UpstreamServe`, full `notificationSource()`) |
| Authenticated `--relay` backhaul (producer → relay swarm) | we dial | Only with `-Dcardano.bean.leios.relay.serveVotes=true` | **Votes-only by default** — `votesOnlyLayer()` filters out every offer and pins `block`/`txs` empty; full store iff `-Dcardano.bean.leios.relay.serveFull=true` | `FullNodeMain.java:2661-2691`; `LeiosRelayStore.java:630-693`; `RelayUpstreamClient.java:285-294`; mux 19 admitted only at `dbc3142a7` (`RelayUpstreamProtocols.java:39-70`) — **NOT deployed** |
| Chain-sync follow bearer | either | NO (gated off, #165) | — | `NodeFollower.java:509-527` (`followBearerOpensDemoLeios`); `FullNodeMain.java:3473-3477` |
| Relay swarm → its public subscribers | they dial the relay | Votes only, **no offers, no bodies** | `votesOnlyServable` decodes a raw vote ring; fetch half hard-empty | `InboundN2nListener.java:694-712`, `:857-884`; `LeiosVoteBuffer.java:30-41` ("carries votes only") |

So today, bean's EBs are offered exclusively to peers that dial bean directly (through
the `ssh -R` TCP forwarder — they all appear as `127.0.0.1`), and the distribution tier
(the relay swarm) never emits a `BlockOffer` for anything. Per the verified contract, a
conformant Haskell peer that did not dial us and was not offered our EB by a relay
**will never fetch it inside the vote window** — the announcing (non-cert) RB header
does not write `offerings`. Our announced-but-unfetchable EBs can only be repaired
post-certification via the CertRB path, which is too late for their votes.

### 1.3 Offer consumption (in-degree 1) and what the one link does right

`followIntoImpl` (`LeiosEbFollower.java:1051-1166`), on the single standing connection:

- `BlockOffer` → fetch the body on the same link (safe: offer ⇒ possession), verify
  hash, `putEb`, then hand the closure to the puller (`puller.ebOffered`) — defer
  `DEFER_MILLIS = 2 s` for the peer's `BlockTxsOffer` before laddering
  (`:1077-1104`; `LeiosClosurePuller.java:110-120`, `:242-257`).
- `BlockTxsOffer` → the peer's completeness signal: pull the whole closure on the
  standing link, stand the ladder down; on a short pull, escalate to throwaways
  (`:1106-1151`). Acquisitions are ledgered as `PATH_OFFER`
  (`LeiosClosurePuller.java:101-102`).
- `Votes` → `store.putVotes` (`:1153-1155`).
- `BlockAnnouncement` → deliberately nothing (`:1160-1162`); announcements enter via
  the ChainSync header instead (below).

### 1.4 The ladder is offer-blind, and only negatively informed

- Ring: static, boot-time (`LeiosClosureSourceResolver.java:65-141`;
  wired `FullNodeMain.java:2802-2808`).
- Triggers: standing offer (`ebOffered`), failed standing pull (`escalate`), and the
  header-derived announcement → `announcedClosureAcquirer` →
  `puller.escalateAfter(point, ANNOUNCE_CLOSURE_DEFER_MILLIS)` — the blind dial
  (`LeiosProducerService.java:2278-2290`; `FullNodeMain.java:2776-2788`, `:5399-5402`;
  header intake gated by `-Dcardano.bean.leios.announce.fromHeader`,
  `MultiPeerFollower.java:1045-1055`, `:4234`).
- Wave composition: half re-dials of `EB_ABSENT` answerers, half fresh rotation —
  no positive term exists (`LeiosClosureSources.claimWave`, `:530-577`;
  `AbsentMemory`, `:341-371`).
- Measured consequences (owner's numbers, consistent with this structure): ~66% of
  in-window attempts return `EB_ABSENT`, in lockstep across sources — because the dial
  time, not the peer, decides (the code itself documents the same curve: 0.3–12.8%
  SERVED at announce+0..1 s vs 76–91% at +2..4 s, `LeiosClosurePuller.java:267-277`).

### 1.5 Two framing corrections (small, but they change the work)

1. **"Offer everything we acquire" is already implemented** at the store level (F1).
   What is missing is *subscribers on the links that matter* (the backhaul is
   votes-only, the standing link default-serves nothing, the relay tier offers
   nothing). The design work for 3a is link coverage + the relay mechanism, not new
   plumbing in the store.
2. **"We don't use offers to decide whom to ask" is true of the ladder but not of the
   node.** The standing link is fully offer-driven and correct. The defect
   decomposes into (a) offer *intake* limited to one peer and (b) the ladder having
   no access to what little intake exists. Fixing (b) without (a) would be nearly a
   no-op: one peer's offers are already consumed on that peer's own link, so an
   offer book fed by one link would almost always be empty at wave time.

---

## 2. The design

Five pieces, ordered by dependency. D1+D2+D3 are the core; D4 is a statement of what
does not change; D5/D6 cover our own EBs' egress and the relay trap.

### D1 — `LeiosOfferBook`: positive per-(point, peer) provenance

New class in `network-protocols/.../leios/demo/` (sibling of `AbsentMemory`, same
bounded-LRU discipline):

- `recordBody(DemoPoint, LeiosClosureSource offerer)` — a `BlockOffer` was seen.
- `recordClosure(DemoPoint, LeiosClosureSource offerer)` — a `BlockTxsOffer` was seen.
- `List<LeiosClosureSource> closureOfferers(DemoPoint)` /
  `bodyOfferers(DemoPoint)` — insertion-ordered (earliest offer first: the peer that
  had it first has had it longest).
- Bounded by point (LRU, e.g. 128 points — mirrors
  `AbsentMemory.MAX_TRACKED_POINTS = 64` scaled for two categories), synchronized,
  values are the ring's own `LeiosClosureSource` records. Heap: KBs.
- One listener seam: `onClosureOffer(DemoPoint, LeiosClosureSource)` so an offer
  *event* can trigger acquisition immediately (D3) instead of waiting for the next
  rung poll. The book itself never dials.

Peer identity: keyed by the **ring source the intake link was dialed as**, but the
offer-directed dial (D3) must target the **resolved socket address pinned at connect**
— the musashi relay name has 8 A-records, so re-resolving `host:port` for the fetch may
land on a different backend than the one that offered. The intake link captures its
remote address once (`Mux` already exposes `peerLabel()`); the book stores both. This
is an inference about magic-164 DNS behaviour from the memory notes ("reconnect
re-resolves the relay DNS (8 A-records)", `LeiosEbFollower.java:143-145`) — verify
with one `dig` before implementing; if each ring entry is a single-A name, skip the
pinning and keep the source as-is.

### D2 — Multi-peer offer intake: notify-only listener per ring source

Add a lightweight **`LeiosOfferIntake`** loop, one per ring source that is not the
standing link (so N−1 ≈ 12 on the current producer), started next to `leios-eb-fetch`
in `FullNodeMain` (~`:2794`). Each loop:

1. Dials its source, handshakes `initiatorOnly=true` (these links never serve),
   keepalive, then drains mux 18 only: `RequestNext` → decode → repeat — the same
   shape as `followIntoImpl` minus every fetch.
2. On `BlockOffer(point, size)` → `offerBook.recordBody(point, source)`. **No body
   fetch on this link.** (The store may fetch later via D3 on a throwaway.)
3. On `BlockTxsOffer(point)` → `offerBook.recordClosure(point, source)` → fires the
   book's listener (D3).
4. On `Votes` → deposit through a **vote dedup gate** (below), then
   `store.putVotes`.
5. On `BlockAnnouncement` → optional forward to
   `LeiosProducerService.onRbAnnouncement` (it is idempotent —
   `byRbHash.computeIfAbsent`, `LeiosProducerService.java:2270-2305`); keep this OFF
   in the first cut to hold the change surface down, since header-derived
   registration already runs (`announce.fromHeader`).
6. Reuses the existing half-quiet watchdog + backoff verbatim
   (`LeiosEbFollower.java:134-147`, `:475-504`) — an intake that goes quiet only
   narrows the offer horizon; reconnect with backoff, never rotate (each intake IS
   its ring slot).

**The vote dedup gate is mandatory, not an optimization.** Today votes flow
`followIntoImpl → store.putVotes` on one link (`LeiosEbFollower.java:1153-1155`); every
`putVotes` batch is re-broadcast to ALL downstream subscribers
(`LeiosRelayStore.java:296-315`). With 13 intake links carrying the same network votes,
an ungated deposit would republish each vote ~13× to every subscriber and re-enter the
producer tally 13× (the tally dedups by seat, `onDemoVotes`, but the wire fan-out and
the BLS verify work would not). Gate: a bounded seen-set keyed exactly like
`LeiosVoteBuffer.dedupKey` (rbHash:voterId:sig — `LeiosVoteBuffer.java:147-151`),
sized to the vote window (a few thousand entries, LRU), consulted before `putVotes`;
a batch is filtered element-wise and deposited only if non-empty. Place it in front of
the store (shared by all intakes AND the standing link) so the standing link stops
re-broadcasting relay-echoed copies of our own votes too.

Cost: 12 sockets + 2 virtual threads each; notification traffic is tiny (offers
~60 B, votes ~100 B; announcements ~900 B). This is strictly cheaper in steady state
than today's blind waves (up to 8 throwaway sockets per rung per EB). One real cost:
each (re)connect must drain the peer's offer **seed** before reaching live offers,
one notification per `RequestNext` round trip. Bean seeds 32+32; the Haskell peers'
seed size is not verified from here (inference) — measure it on the first intake link
(count notifications before the first live-slot offer). If a peer seeds hundreds, a
reconnect mid-window costs that EB; acceptable because intakes are redundant by
construction.

### D3 — Offer-directed acquisition (the ladder learns to aim)

Three changes to the existing machinery, no new scheduler:

1. **Wave composition consults the book first.**
   `LeiosClosureSources.claimWave` (`:530-577`) gains a leading term:
   - first, up to `width` sources from `offerBook.closureOfferers(point)` (near-certain
     SERVED — they announced closure completeness);
   - then `bodyOfferers(point)` (they hold the body; the closure usually follows within
     ~1 s upstream);
   - then the existing halves (absent-redial, fresh rotation) fill the remainder —
     unchanged, so an empty book reproduces today's wave exactly.
   The one-dial-per-source claim, saturation fallback, and cancellation machinery all
   stay as-is.

2. **A closure offer is an event, not a poll result.** The book's
   `onClosureOffer(point, source)` calls a new
   `LeiosClosurePuller.offerDirected(point, source)`: if the closure is not held and
   the vote window (or the certify salvage horizon) is open, dial **that one source**
   on a throwaway immediately, under the existing permit semaphore
   (`LeiosClosurePuller.java:153-156`, `:366-368`), reported to the listener as path
   `OFFER_DIRECTED`. If a defer/ladder is pending for the point, this replaces its
   next rung (the ladder thread's `store.hasTxs` re-check at `:361` already makes it
   stand down once the dial lands). This is the piece that converts the measured
   p50 ≈ 2650 ms seen→closure into ~(offer latency + 1 RTT + transfer).

3. **The blind fallback stays, demoted and measured.** When NOBODY has offered by the
   time a rung fires, the rung dials as today. This is deliberate, for three reasons:
   - *Our offer horizon is only as wide as our subscription set.* Absence of an offer
     in the book is evidence about our 13 subscriptions, not about the network — the
     epidemic can be everywhere else.
   - *The announcement is signed evidence the EB exists* (at the forger), and the
     measured possession curve (76–91% by +2..4 s) says blind dialing at +2 s has good
     odds even with zero offer intake.
   - *A blind body request is not connection-fatal in practice*: the prototype answers
     an un-offered `BlockRequest` with the empty-body sentinel we now classify as
     `EB_ABSENT` (`LeiosEbFollower.java:907-918`) rather than resetting; only a
     closure request naming missing txs error-kills, and it does so on a throwaway
     socket by design (`LeiosClosurePuller.java:30-53`).
   The contract-purist alternative (no offer → no fetch → no vote) is rejected for
   now: participation is the objective, and bean's un-offered fetches are absorbed by
   the prototype's tolerant fetch server. Revisit only if upstream starts penalizing
   un-offered requests.
   Demotion is measured, not assumed: label blind rungs `LADDER_<n>` (today's label)
   vs `OFFERED_<n>` / `OFFER_DIRECTED` so the ledger and the fetch journal
   (`LeiosClosureFetchJournal`, wired at `FullNodeMain.java:2809-2818`) split the
   yield per policy. Expected signature if the design works: `EB_ABSENT` share of
   attempts collapses on offered dials and survives only on blind ones.

4. (Cleanup, same file) With the book live, the absent-redial half of a wave becomes
   partly redundant for subscribed sources — an offer supersedes polling. Keep the
   redial logic; the book term simply ranks ahead of it. No behavioural change when
   the book is cold.

### D4 — Header-derived awareness: what stays, what stops

Stays, unchanged:
- `announce.fromHeader` registration from the validated ChainSync header
  (`MultiPeerFollower.java:4234`, sink at `FullNodeMain.java:5076-5081`) — it opens
  the vote context and the accounting row at the earliest trustworthy moment
  (`LeiosProducerService.onRbAnnouncement`, `:2254-2305`), supplies the expected
  size, and stamps `announceSeenMillis` for the lateness decomposition.
- The announcement-triggered `escalateAfter(point, announceDeferMillis)`
  (`FullNodeMain.java:2778-2788`) — but its *meaning* shifts: it now arms the ladder
  whose early rungs will usually be satisfied by an `offerDirected` dial or an
  offered wave before any blind dial fires. Recommended default once D2/D3 are live:
  `-Dcardano.bean.leios.closure.announceDeferMillis=2000` (the measured dead zone),
  so the announcement stops triggering announce+0 blind dials at all — the book
  covers +0..2 s if anyone actually has it that early.

Stops being a fetch trigger *in effect* (not by deleting the path): the announcement
alone no longer causes the first dial in the common case; an offer does. The fallback
ladder it arms is the safety net, visible as `LADDER_*` rows.

### D5 — Egress: putting bean's own EBs into the offer graph

For OTHER nodes to vote on OUR announced EBs, someone must offer them within
[announce+3, announce+7]. Today only inbound dialers get that offer (§1.2). Three
levers, all existing code:

1. **Backhaul full layer**: `-Dcardano.bean.leios.relay.serveVotes=true` +
   `-Dcardano.bean.leios.relay.serveFull=true` (`FullNodeMain.java:2670-2691`) so the
   relay swarm *receives* offers + can fetch bodies. Requires mux 19 admitted on BOTH
   ends (`dbc3142a7`, `RelayUpstreamProtocols.java:52-60`) — the file itself documents
   the deploy order: producer binary first, then arm the relay, one relay before the
   fleet. Note the stale comment at `RelayUpstreamClient.java:286-288` ("mux 19 is not
   even in RelayUpstreamProtocols.PROTOCOLS") — no longer true after `dbc3142a7`; fix
   with the implementation.
2. **Relay re-offers** — D6. Without it, lever 1 only stocks the warehouses; nobody is
   told they may shop.
3. **Upstream duplex serve**: `-Dcardano.bean.leios.eb.serveUpstream=true`
   (`LeiosEbFollower.java:203`) offers our layer to the peer(s) we dial. With D2's
   intake links this could later widen to every intake link (each is a dialed
   connection that could serve duplex), but do NOT do that in the first cut — 13
   duplex serves is 13 × (2 responder threads + a store subscription), and the
   subscription-leak discipline (`UpstreamServe.close`, `LeiosEbFollower.java:619-705`)
   would need replicating per intake. Measure lever 1+2 first.

### D6 — The relay trap: the swarm must offer, and the cheap mechanism exists

**Yes, the relay must offer.** Under the verified contract a serve-only relay is
invisible during the vote window: no peer requests a point absent from that link's
`offerings`. A disk-backed EB store that serves but never offers only helps the
post-cert salvage path.

**The objection that blocked it is already solved in this repo, twice.** The stated
cost — "a queue in front of the vote ring (megabytes of old gen across 64 subscribers)
or a thread per subscription" — assumes per-subscriber buffering. Both existing
carriers avoid exactly that:

- `LeiosRelayStore`: one shared append-only log, per-subscriber cursor, GC to the
  slowest cursor (`LeiosRelayStore.java:52-64`, `:116-147`).
- `LeiosVoteBuffer`: one fixed circular array, per-subscriber `long` cursor, lag-out
  fast-forward so a stalled subscriber pins nothing (`LeiosVoteBuffer.java:30-41`,
  `:75-83`, `:212-224`).

Design for the relay (separate repo; stated here as the contract the bean side
enables):

1. **Offer ring beside the vote ring, same pattern.** A fixed array of raw
   wire-encoded `DemoLeiosNotify` offer messages (`BlockOffer` ~60 B, `BlockTxsOffer`
   ~40 B), capacity e.g. 256 → ~15 KB TOTAL, shared across all subscribers.
   Per-subscriber cost: one more `long` cursor. An offer that lags out is simply not
   re-sent — harmless, offers are only useful for ~a minute, and the point stays
   fetchable.
2. **One monitor, no extra threads.** `Subscription.next()` today parks on the vote
   ring's `lock`; the offer ring appends under the SAME lock and notifies it. `next()`
   returns the earlier of (next offer, next vote) by comparing the two cursors —
   offers first at equal availability (they are deadline-critical). One serving thread
   per connection already exists (`DemoLeiosNotifyServer`); nothing new blocks on two
   sources because there is one monitor.
3. **Offer only what is verified held.** The ring is appended by the relay's EB-store
   insert path (post hash-verification), mirroring `AcquiredEb` — never by
   pass-through of the producer's own offer stream. Offer `BlockTxsOffer` only when
   the full closure is held (the error-kill contract, `LeiosClosurePuller.java:30-36`).
4. **Bean-side facade cost is near zero.** The transport already carries raw
   `DemoLeiosNotify` bytes and decodes them generically
   (`InboundN2nListener.LeiosVoteSource.RawSource`, `:143-155`; `DecodingSource.next`
   just calls `DemoLeiosNotify.decode`, `:895-905`) — offer bytes flow through the
   existing `leiosVoteSource` seam **unchanged**. The only bean-side change is the
   fetch half: `votesOnlyServable` pins `block`/`txs` to empty
   (`InboundN2nListener.java:864-884`). Add an optional owner-neutral fetch capability
   to `Settings` (mirror of `LeiosVoteSource`: `Optional<LeiosFetchSource>` serving
   raw body/txs bytes by point), used to build a full `LeiosServable` instead of the
   votes-only one at `:694-712`. Rename the seam (`leiosNotifySource`) or keep the old
   name with a doc note — reviewer's choice.

---

## 3. Vote-window feasibility (3d)

Window: `[announce+3, announce+7]`, 1 s slots (`LeiosParams.java:75-96`; magic-164
`lHdr=1, lVote=4`). Budget for the offer-driven path, per EB announced at slot `aw`:

| step | when | evidence |
|---|---|---|
| forger inserts + offers | `aw` | contract (`AcquiredEb` on insert) |
| 1-hop peers (the ring relays) fetch + insert + offer | `aw + 1..3` | measured possession curve: 76–91% SERVED at +2..4 s (`LeiosClosurePuller.java:267-277`) — i.e. relays hold full closures by then |
| bean's intake sees the offer | insert + one outstanding `RequestNext` | pull-based wire; the intake keeps one request outstanding continuously |
| `offerDirected` throwaway dial: connect + handshake + body + closure | 0.3–1.5 s typical | `EB_ABSENT` p50 92 ms / p90 550 ms round trips (`LeiosClosureSources.java:336`); closure transfer bounded by 500 KB/request |
| closure held | `aw + 2..4.5` | inside `[aw+3, aw+7]` with ≥2.5 s margin in the common case |

The epidemic needs one hop from the forger before any offer can reach us, so the
offer-driven path *cannot* beat `aw+~1.5` — which is fine: voting cannot start before
`aw+3` anyway (`LeiosParams.votingOpensAt`, `:76-79`). The blind fallback exists
precisely for the tail where our 13 subscriptions all sit >1 hop from a given forger.

**How many subscriptions, to whom:** all 13 ring sources (they are already dial
targets; the intake is cheaper than the blind waves it displaces). What matters is not
the count but *operator diversity* — 13 subscriptions behind one 8-A-record DNS name is
fewer than 13 vantage points (see D1's pinning note). If cost ever matters, the
knee is at ~4–6 sources spanning independent operators; below that, one wedged
upstream (the measured ~50-minute half-quiet episodes,
`LeiosEbFollower.java:149-162`) meaningfully narrows the horizon.

---

## 4. What this design deliberately does NOT do

- No change to the store's publication invariant, the vote publication path
  (`putVotes`/`publishOwnVotes`), the committee lifecycle, or Gate B.
- No standing-link removal: it stays the one full follower (fetch-on-offer is correct
  and cheap there).
- No new scheduler: the puller's defer/rung/permit machinery is reused; only wave
  composition and one event entry point change.
- No relay-side implementation in this repo — only the facade seam (D6.4) and the
  serve flags (D5.1).

## 5. Deployment and restart cost

Everything bean-side lands in ONE producer binary. `-D` flags also require a JVM
restart, so there is no flag-only path — bundle it all into a single restart:

- **Producer restart #1 (the only one):** D1+D2+D3 code, vote dedup gate, plus flags
  `leios.relay.serveVotes=true`, `leios.relay.serveFull=true`,
  `closure.announceDeferMillis=2000`. `dbc3142a7` (mux 19 admission) is already in
  this branch, so the same binary satisfies the "producer first" half of the both-ends
  rule (`RelayUpstreamProtocols.java:52-60`). serveFull ahead of the relays being
  ready is safe — it only changes what the backhaul subscriber is offered.
- **Relays (restart freely, no signing cost):** carriage of bodies + the offer ring
  (D6), one relay first, then the fleet.
- Rollback: every new behaviour behind the existing lenient `-Dcardano.bean.leios.*`
  parsing convention; `raceWidth`-style "1/unset restores the old dialer" precedent
  (`LeiosEbFollower.java:101-112`) — an `offerBook.enabled=false` (or absent intake
  peers list) must reproduce today's byte-for-byte behaviour.

## 6. Measurability and visible failure modes

Acceptance predicates (all from existing seams — the journal, the vote ledger, the
egress counters):

1. `EB_ABSENT` share of in-window attempts: ~66% today → near-zero on
   `OFFERED_*`/`OFFER_DIRECTED` dials; whatever remains concentrates on `LADDER_*`
   (blind) rows. If it does NOT split that way, the offer signal is not what we think
   — stop and re-measure before building more.
2. Offer-book hit rate: fraction of votable EBs with ≥1 closure offer recorded before
   `aw+3` (new gauge on the 🌿 status line). This is the direct health metric of the
   intake; it degrades visibly when intake links wedge.
3. `seen2closure` p50: ~2650 ms today → expect ≤1500 ms for offered points.
4. `NO_CLOSURE_LADDER_EXHAUSTED` rate (vote ledger): should fall toward the true
   "nobody in our horizon had it" residual.
5. Egress (D5/D6): relay-side offer-ring appends and mux-19 serves per EB; and the
   network-credited turnout on OUR announced EBs (the 10–15% credited number) — the
   only metric that tests the egress half end-to-end.

Failure modes and their visibility: intake starvation → gauge 2 collapses, blind
fallback keeps today's participation (no regression floor); duplicate-vote storms →
the dedup gate's drop counter (add one, mirroring
`LeiosVoteBuffer.droppedCount`); offer-directed dial to a DNS-flipped backend →
`EB_ABSENT` on `OFFER_DIRECTED` rows specifically (gauge 1 catches it and attributes
it).

## 7. Risks / open questions for review

1. **Haskell seed size on subscribe** (D2) — unmeasured; a huge seed delays a
   reconnected intake's live offers. Measure on the first link; if large, consider
   accepting only the newest seed entries by slot.
2. **DNS multi-A provenance** (D1) — verify how many ring entries are multi-A names;
   pinning adds a field to the book but no protocol work.
3. **Peer-side subscription budget** — 13 producers each holding 13 subscriptions is
   fine; if the whole fleet adopts this, upstream relays hold O(fleet) notify
   responders. Their `MAX_SUBSCRIBERS`-equivalents are unknown from here.
4. **Does upstream tolerate un-offered `BlockRequest` indefinitely?** Today it answers
   the sentinel. If a future respin makes un-offered requests a violation, the blind
   fallback must be dropped — the design isolates it so that is one deletion.
5. **`onRbAnnouncement` from intake links** (D2.5) — left off in the first cut;
   turning it on later gives announcement awareness even when ChainSync lags, at the
   cost of N-fold idempotent calls.

## 8. Implementation inventory (for the implementer)

| Change | Files | Tests (TDD: red first) |
|---|---|---|
| D1 offer book | new `LeiosOfferBook.java` (network-protocols/leios/demo) | unit: bounded LRU, ordering, listener fire-once semantics |
| D2 intake loops + vote dedup gate | `LeiosEbFollower` (extract the drain shape) or new `LeiosOfferIntake.java`; `FullNodeMain` wiring near `:2794`; dedup gate class | loopback: two intakes, one store — offers recorded per source, votes deposited once; regression: duplicate `Votes` batch is not re-broadcast (extend `Regression_leios_vote_delivery_order_matches_broadcast`) |
| D3 wave/book integration + `offerDirected` | `LeiosClosureSources.claimWave`, `LeiosClosurePuller` | wave prefers closure-offerers > body-offerers > absent/fresh; empty book reproduces today's wave byte-for-byte; `offerDirected` respects permits and stands down on `hasTxs`; extend `Regression_offer_starved_eb_closure_pull` |
| putEb duplicate-offer dedup | `LeiosRelayStore.putEb` | store test: second putEb of same point appends no second BlockOffer |
| D5 flags + stale comment | ops config; `RelayUpstreamClient.java:286-288` comment | existing `RelayUpstreamClientLeiosServeTest` covers the serve path |
| D6 facade fetch seam | `InboundN2nListener.Settings` + `votesOnlyServable` successor | facade test: offer bytes pass the raw seam; fetch capability serves bodies |

Path labels to add: `OFFERED_<rung>`, `OFFER_DIRECTED` in
`LeiosClosurePuller.AcquisitionListener` consumers (`LeiosVoteLedger`).
