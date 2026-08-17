/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.consensus;

import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainExtension;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.Optional;

/**
 * A per-peer candidate chain: an anchored, bounded sequence of <em>validated</em> Conway headers,
 * maintained from one peer's ChainSync stream — extend on RollForward, truncate on RollBackward
 * (Stage C1 of {@code lode/plan/chain-selection-multi-peer.md}). Its tip {@link SelectView} is what
 * chain selection (Stage D/E) compares across peers via {@link ChainOrder}; its headers name the
 * bodies to BlockFetch once the chain is chosen.
 *
 * <p>The fragment hangs off an <b>anchor</b> hash (the intersection with our chain). A header is
 * admitted only if it links to the current tip (its {@code prevHash} matches), <em>succeeds that
 * tip's block number</em> (A-HIGH-03 — see {@link #extend}), <em>and</em> passes the injected {@link
 * HeaderVerifier} (the Praos header validation — wired to {@code HeaderMonitor}
 * in Stage C2; injected here so the fragment bookkeeping is testable without the crypto/nonce
 * state). The fragment is a sliding window bounded to {@code maxLength} headers (~{@code k}): a
 * reorg is bounded by {@code k}, so headers older than that are never needed; when the window
 * overflows the oldest header is dropped and the anchor advances to it.
 *
 * <p><b>#184 forward-catch-up anchor hold.</b> When a {@link CommittedChain} oracle is injected
 * (the 4-arg constructor) the window will <em>not</em> advance its anchor past a header we have not
 * yet committed. Without this, a chain merely {@code >k} <em>ahead</em> of us (a linear catch-up,
 * or the true fork point after a testnet respin) races the anchor above our committed tip, the
 * reorg executor loses its stored common ancestor, and bean misreads the catch-up as an
 * unrecoverable {@code >k} fork and wedges. Holding the anchor at the last committed header keeps a
 * stored ancestor for the reorg so bean adopts the ahead chain and converges; the anchor slides
 * again the instant we adopt. Memory stays bounded by a hard ceiling for the rare un-adopted
 * runaway fork. The 3-arg constructor keeps the pure k-bounded window, byte-identical to before
 * this fix.
 *
 * <p>Not thread-safe across peers by sharing — each peer owns its own fragment on its own virtual
 * thread; methods are {@code synchronized} so a reader (selection) sees a consistent snapshot.
 */
public final class CandidateFragment {

  /** Validates a header before it is admitted to a fragment (the Praos header check). */
  @FunctionalInterface
  public interface HeaderVerifier {
    boolean verify(BlockHeader header);
  }

  /**
   * #184: tells the fragment whether a header hash is already on <em>our</em> committed chain (a
   * stored block). Injected — not a hard dependency on {@code storage} — so the fragment stays in
   * {@code consensus}. Used to keep the sliding-window anchor at our committed tip during a forward
   * catch-up (see {@link #extend}).
   */
  @FunctionalInterface
  public interface CommittedChain {
    boolean contains(byte[] headerHash);
  }

  /** A fragment entry: the header plus its cached identity hash (so we don't re-hash on scans). */
  private record Entry(BlockHeader header, byte[] hash) {}

  /**
   * #184 forward-catch-up anchor hold — how far the un-committed prefix may grow beyond {@code
   * maxLength} before the hard ceiling forces the window to slide anyway (a defensive memory bound
   * a healthy catch-up never approaches, since selection adopts each flush and drops the committed
   * prefix). Only consulted when a {@link CommittedChain} oracle is injected (the 4-arg
   * constructor); the pure k-bounded window (3-arg) is byte-identical to before this fix.
   */
  private static final int CATCHUP_RETENTION_MULTIPLIER = 64;

  /**
   * BEAN-AR-20260818-01 — <b>hard ceiling on a candidate header's slot.</b> The header validator
   * wired in as the {@link HeaderVerifier} evolves its epoch nonce to the header's epoch <em>before
   * any cryptography runs</em> (one Blake2b {@code PraosNonces.tickEpoch} per epoch crossed), so an
   * unbounded slot is an unbounded pre-authentication loop: a single 9-byte {@code uint} of {@code
   * 2^62} costs {@code epochOf(2^62)} ≈ 10¹³ hash+allocate iterations — days of one carrier thread
   * at 100% CPU, held under this fragment's monitor (see {@link #extend}), per adversarial peer.
   *
   * <p>{@code 2^31} slots is ≈ 68 years at the 1-second Shelley-onward slot length: the live
   * networks are at slot ≈ 1.7·10⁸ (mainnet, 2026), so this is ~12× the largest slot any network has
   * reached and no conforming peer can produce a header above it this century. It bounds the tick
   * loop to {@code 2^31 / epochLength} iterations (≈ 5·10³ on mainnet's 432 000-slot epochs) even
   * for the first header off an unpositioned anchor, where no parent slot is available to bound
   * against.
   */
  static final long MAX_HEADER_SLOT = 1L << 31;

  /**
   * BEAN-AR-20260818-01 — <b>largest slot advance one candidate header may make over its parent</b>
   * (enforced whenever the parent's position is authoritative, which after the first admitted header
   * is always). 4 320 000 slots is 50 days at the 1-second slot length — ten mainnet epochs — so it
   * bounds the pre-crypto epoch-tick loop to ≤ 11 iterations per header on mainnet.
   *
   * <p><b>Headroom against conforming traffic.</b> The fragment walks a peer's chain header by
   * header, so this bounds the gap between <em>consecutive blocks</em>, never how far behind the
   * fragment is: a node resuming after months off still receives its anchor's immediate successor
   * first. On mainnet ({@code f = 0.05}) a 50-day empty-slot run has probability {@code 0.95^(4.32e6)}
   * — indistinguishable from zero, and a chain halted that long is dead regardless. The generous 50
   * days (rather than one epoch) is for the dev/test networks bean also follows, where a devnet
   * genuinely can be stopped for weeks and then resume the same chain with a wall-clock-sized slot
   * gap.
   */
  static final long MAX_SLOT_ADVANCE_OVER_PARENT = 4_320_000L;

  private final HeaderVerifier verifier;
  private final int maxLength;
  private final Deque<Entry> entries = new ArrayDeque<>();
  private ChainExtension.Parent anchorParent;
  private final boolean enforceExactChainExtensions;

  /**
   * #184: our committed-chain oracle. When present ({@link #holdAnchorForCatchUp}) the window will
   * not slide its anchor past a header we have not yet committed — otherwise a chain merely {@code
   * >k} AHEAD of us (a linear catch-up, or the true fork point after a testnet respin) races its
   * anchor above our tip and the reorg executor loses its stored common ancestor, misreading the
   * catch-up as an unrecoverable {@code >k} fork and wedging the node.
   */
  private final CommittedChain committed;

  private final boolean holdAnchorForCatchUp;
  private final int maxRetained;

  // #124: the tip, published LOCK-FREE for the hot read path. The producer's mayForge reads every
  // peer's tip each slot (CandidateRegistry.candidateTips → frag.tip, ×20 pools) — it must never
  // block on this fragment's monitor, which extend() holds across verifier.verify (header VRF/KES).
  // A peer in a catch-up burst rapid-firing extend() would otherwise starve tip(); and because
  // candidateTips() holds the registry lock while calling tip(), ALL forge threads + selection then
  // freeze on the registry monitor (proven 48–188 s leaps). The writers publish the tip here under
  // this monitor; tip() reads the volatile WITHOUT locking. See
  // lode/research/consensus/forge-on-fork-stall.md.
  private volatile SelectView tipSnapshot; // null ⇒ no headers yet

  /**
   * A pure k-bounded sliding window — the anchor always advances when the window overflows {@code
   * maxLength} (byte-identical to before #184). Use the 4-arg constructor to enable the
   * forward-catch-up anchor hold.
   */
  public CandidateFragment(byte[] anchorHash, HeaderVerifier verifier, int maxLength) {
    this(anchorHash, verifier, maxLength, null);
  }

  /**
   * #184: as {@link #CandidateFragment(byte[], HeaderVerifier, int)} but with a {@link
   * CommittedChain} oracle so the window holds its anchor at our committed tip during a forward
   * catch-up. When {@code committed} is {@code null} this is exactly the pure k-bounded window.
   *
   * @param committed our committed-chain membership test (a stored-block check), or {@code null}
   *     for the pure k-bounded window
   */
  public CandidateFragment(
      byte[] anchorHash, HeaderVerifier verifier, int maxLength, CommittedChain committed) {
    this(ChainExtension.Parent.hashOnly(anchorHash), verifier, maxLength, committed, false);
  }

  /**
   * Construct a fragment with an authoritative anchor position. {@code
   * enforceExactChainExtensions} is the owner gate on <em>slot progression</em> only; exact
   * block-number succession is unconditional wherever the parent's position is known (see {@link
   * #extend}), which for a positioned anchor is every admitted header.
   */
  public CandidateFragment(
      ChainExtension.Parent anchorParent,
      HeaderVerifier verifier,
      int maxLength,
      CommittedChain committed,
      boolean enforceExactChainExtensions) {
    if (maxLength < 1) {
      throw new IllegalArgumentException("maxLength must be positive: " + maxLength);
    }
    this.anchorParent = java.util.Objects.requireNonNull(anchorParent, "anchorParent");
    this.verifier = verifier;
    this.maxLength = maxLength;
    this.enforceExactChainExtensions = enforceExactChainExtensions;
    this.holdAnchorForCatchUp = committed != null;
    this.committed = committed;
    this.maxRetained =
        holdAnchorForCatchUp
            ? Math.max(maxLength, Math.multiplyExact(maxLength, CATCHUP_RETENTION_MULTIPLIER))
            : maxLength;
  }

  /**
   * Admit {@code header} to the fragment on a RollForward. Returns {@code false} (leaving the
   * fragment unchanged) if it does not link to the current tip, does not succeed its parent's block
   * number, or fails the verifier — a peer that sends such a header is offering an invalid/forked
   * candidate. On success the bounded window slides: an overflowing oldest header is dropped and
   * the anchor advances to it.
   *
   * <p><b>Block-number succession is NOT owner-gated</b> (2026-08-17 review, A-HIGH-03). {@code
   * block_number} is the FIRST fork-choice clause ({@link ChainOrder#preferCandidate}) yet no
   * cryptographic check covers it — {@code HeaderValidator} decodes and discards field 0, and
   * {@link SelectView#from} copies it verbatim. A single-elected-slot adversary could therefore
   * offer a KES/VRF-valid header that links to the honest tip but stamps {@code block_number = tip
   * + 10^6}: it would win clause 1 against every honest successor at {@code tip+1, tip+2, …} and
   * pin bean forever on a one-block fork. {@code parent.blockNo + 1} is a contextual rule every
   * honest Praos header satisfies, so it is enforced here whenever the parent's position is known —
   * always for a header extending an in-fragment tip (the tip header IS the authority), and at the
   * anchor whenever the caller supplied a positioned {@link ChainExtension.Parent}. A hash-only
   * anchor ({@link ChainExtension.Parent#hashOnly}) carries no block number to succeed, so those
   * legacy/snapshot-start callers keep their hash-link-only admission for the FIRST header off the
   * anchor and are held to exact succession from the second header on. Slot progression stays on
   * the owner gate ({@code enforceExactChainExtensions}) — that posture is unchanged here.
   *
   * <p><b>The far-future-slot bound is NOT owner-gated either</b> (BEAN-AR-20260818-01). The header
   * validator wired in as the verifier evolves its epoch nonce up to the header's epoch
   * <em>before</em> it checks any signature, so the header's slot alone decides how much work an
   * unauthenticated peer can buy — and this method holds the fragment's monitor across that verify,
   * so the spin blocks this fragment's rollback/snapshot/teardown too. {@link #MAX_HEADER_SLOT} and
   * {@link #MAX_SLOT_ADVANCE_OVER_PARENT} are therefore checked <em>first</em>: before linkage, and
   * before the verifier is ever entered.
   */
  public synchronized boolean extend(BlockHeader header) {
    Entry tip = entries.peekLast();
    ChainExtension.Parent parent =
        tip == null
            ? anchorParent
            : new ChainExtension.Parent(tip.header().blockNo(), tip.header().slot(), tip.hash());
    if (!plausiblySlotted(header.slot(), parent)) {
      return false; // implausibly-far-future slot — refused before any pre-crypto epoch evolution
    }
    if (!ChainExtension.isExtension(
        parent,
        header.blockNo(),
        header.slot(),
        header.prevHash(),
        enforceExactChainExtensions,
        /* requireExactBlockNo= */ parent.positioned())) {
      return false; // does not contextually extend the candidate tip
    }
    if (!verifier.verify(header)) {
      return false; // Praos-invalid header — not admitted
    }
    entries.addLast(new Entry(header, header.headerHash()));
    while (entries.size() > maxLength) {
      // #184 forward-catch-up anchor hold. Normally the k-bounded window drops its oldest header
      // and
      // advances the anchor. But if that oldest header is NOT yet on OUR committed chain, dropping
      // it
      // pushes the anchor ABOVE our committed tip — and the reorg executor then finds no stored
      // common ancestor, so a chain merely >k AHEAD of us (a linear catch-up, or the true fork
      // point
      // of a testnet respin) is misread as an unrecoverable ">k fork" and the node WEDGES (the live
      // leios #184 symptom: tip frozen at block N while the trusted seed held a validated chain far
      // ahead, every adopt reported "fork deeper than k"). So hold the anchor at the last header we
      // have committed; it slides again the moment we adopt (that header becomes committed). A hard
      // ceiling (maxRetained) still bounds memory against an un-adopted runaway fork — which
      // selection bans/adopts long before it is reached.
      if (holdAnchorForCatchUp
          && entries.size() <= maxRetained
          && !committed.contains(entries.peekFirst().hash())) {
        break;
      }
      Entry removed = entries.removeFirst();
      anchorParent =
          new ChainExtension.Parent(
              removed.header().blockNo(), removed.header().slot(), removed.hash());
    }
    tipSnapshot = SelectView.from(header); // #124: publish the new tip lock-free for readers
    return true;
  }

  /**
   * BEAN-AR-20260818-01 — is {@code slot} a plausible date for a header extending {@code parent}?
   *
   * <p>Two bounds, both pure and both cheap enough to run ahead of the hash-linkage compare:
   *
   * <ol>
   *   <li>an absolute ceiling ({@link #MAX_HEADER_SLOT}) that also covers the first header off an
   *       unpositioned ({@link ChainExtension.Parent#hashOnly}) anchor, where there is no parent slot
   *       to measure against; and
   *   <li>a bound on the advance over the parent ({@link #MAX_SLOT_ADVANCE_OVER_PARENT}) wherever the
   *       parent's slot is authoritative — which, after the first admitted header, is always.
   * </ol>
   *
   * <p>Negative slots are refused too: the header decoder's own {@code slot < 0} check runs inside
   * the verifier, i.e. after the epoch evolution this guard exists to bound.
   */
  private static boolean plausiblySlotted(long slot, ChainExtension.Parent parent) {
    if (slot < 0 || slot > MAX_HEADER_SLOT) {
      return false;
    }
    // Clamped so the subtraction cannot overflow for any parent a caller could hand us; `slot` is
    // already bounded above, so the difference always fits.
    long parentSlot = Math.max(0L, parent.slotNo());
    return !parent.positioned() || slot - parentSlot <= MAX_SLOT_ADVANCE_OVER_PARENT;
  }

  /**
   * Truncate the fragment on a RollBackward so {@code toHash} is the new tip. Returns {@code true}
   * when {@code toHash} is the anchor (the fragment empties) or a header within it (later headers
   * dropped); {@code false} when {@code toHash} is below the anchor — a reorg deeper than this
   * fragment, which the caller must handle by re-intersecting with the peer.
   */
  public synchronized boolean rollback(byte[] toHash) {
    if (Arrays.equals(toHash, anchorParent.hash())) {
      entries.clear();
      tipSnapshot = null; // #124: republish (the fragment is now empty)
      return true;
    }
    boolean present = entries.stream().anyMatch(e -> Arrays.equals(e.hash(), toHash));
    if (!present) {
      return false; // below the anchor — re-intersect
    }
    while (!entries.isEmpty() && !Arrays.equals(entries.peekLast().hash(), toHash)) {
      entries.removeLast();
    }
    tipSnapshot = entries.isEmpty() ? null : SelectView.from(entries.peekLast().header()); // #124
    return true;
  }

  /**
   * The candidate tip's {@link SelectView} (empty when the fragment holds no headers yet). Read
   * LOCK-FREE off the volatile {@link #tipSnapshot} the writers publish (#124) — so the producer's
   * per-slot {@code mayForge} (via {@code CandidateRegistry.candidateTips}) never blocks on this
   * fragment's monitor, which {@link #extend} holds across header verification.
   */
  public Optional<SelectView> tip() {
    return Optional.ofNullable(tipSnapshot);
  }

  /** The candidate tip's identity hash (a reference; do not mutate). */
  public synchronized Optional<byte[]> tipHash() {
    return entries.isEmpty() ? Optional.empty() : Optional.of(entries.peekLast().hash());
  }

  /** The headers in the fragment, oldest-first (a snapshot copy). */
  public synchronized List<BlockHeader> headers() {
    List<BlockHeader> out = new ArrayList<>(entries.size());
    for (Entry e : entries) {
      out.add(e.header());
    }
    return out;
  }

  /**
   * FOLLOW-3 (2026-07-13 review §A): an <b>atomic</b> {@code (anchorHash, headers)} snapshot taken
   * under this fragment's monitor. Reading {@link #anchorHash()} and {@link #headers()} as two
   * separate synchronized calls can straddle a concurrent {@link #extend} at {@code maxLength}: the
   * window slides its anchor forward between the two reads, so the returned anchor no longer links
   * to the returned headers. The reorg executor then finds no linking ancestor, {@code
   * switchToFork}'s linkage pre-check fails, {@code reorg} returns false → the follow misreads it
   * as a {@code >k} fork and <b>permanently bans an honest catch-up peer</b>. Taking both under one
   * synchronized block guarantees a consistent pair (the anchor links to {@code headers[0]}).
   */
  public synchronized Snapshot snapshot() {
    List<BlockHeader> out = new ArrayList<>(entries.size());
    for (Entry e : entries) {
      out.add(e.header());
    }
    return new Snapshot(anchorParent.hash(), out); // the record defensively copies both
  }

  /**
   * An atomic {@code (anchorHash, headers)} pair from {@link #snapshot()} — a consistent view the
   * reorg executor consumes so it can never see a torn anchor/headers straddling an {@link
   * #extend}.
   *
   * <p><b>Defensive-copy contract:</b> the compact constructor copies both; {@link #anchorHash()}
   * returns the internal array <em>by reference</em> (do not mutate it), matching {@link
   * CandidateFragment#anchorHash()}.
   */
  public record Snapshot(byte[] anchorHash, List<BlockHeader> headers) {
    public Snapshot {
      anchorHash = anchorHash.clone();
      headers = List.copyOf(headers);
    }
  }

  /** The hash the fragment currently hangs off (a reference; do not mutate). */
  public synchronized byte[] anchorHash() {
    return anchorParent.hash();
  }

  public synchronized int size() {
    return entries.size();
  }

  public synchronized boolean isEmpty() {
    return entries.isEmpty();
  }
}
