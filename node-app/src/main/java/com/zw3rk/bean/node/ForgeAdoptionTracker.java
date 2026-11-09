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
package com.zw3rk.bean.node;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;

/**
 * Emits a per-forge <b>network adoption verdict</b> — did a block <em>we</em> forged actually make
 * it onto the chain the network settled on, or did the network orphan it?
 *
 * <p><b>The verdict is read off bean's own local-canonical chain (task #151).</b> The intuition
 * that this "can't be read off our own ChainDb because a producer's ChainDb always holds its own
 * forge" is only half-true — and the earlier "follow it back by hash" design that grew from it was
 * <em>inverted</em>. bean does not merely append its forges; it <b>follows the network and rolls
 * back off orphaned blocks</b>. So once the followed network tip has <em>settled</em> past a forged
 * block's slot (by the grace margin, out of the volatile reorg window), {@code chainDb.atNumber(N)}
 * tells the truth: it carries our hash iff the network kept our block (ADOPTED), a
 * <em>different</em> hash iff the network replaced it at that height (ORPHANED). This needs no
 * external oracle, so it works on a private testnet like magic-164 where Koios is unavailable.
 *
 * <p><b>Why the old "follow it back from the upstream" design reported every canonical self-forge
 * as ORPHANED</b> (the task #149 RCA — preprod 0% while ~80% on-chain per Koios): ChainSync
 * <em>never re-delivers a block the node already holds</em>. When bean forges block N it appends N
 * to its ChainDb (tip = N) and follows peers forward from its own tip, rolling N+1, N+2 (which
 * build ON TOP of N) — it never re-receives N itself. So the followed hash never equalled the
 * pending forge, ADOPTED never fired, and every forge timed out to ORPHANED once the network passed
 * the grace margin. The semantics were exactly backwards.
 *
 * <p><b>Liveness guard (the wedge hazard).</b> The local-canonical oracle is authoritative <em>only
 * while bean's follow is demonstrably live</em> — its adopted tip within the caught-up threshold of
 * the highest followed (network) slot ({@link #followTrackingNetwork}, reusing {@link
 * ForgeSyncGate#MAX_SLOTS_BEHIND}). If the follow is <b>wedged</b> — bean pinned to its own fork
 * while the network races ahead (the task #114 magic-164 orphaning: bean's ChainDb tip stayed
 * pinned at slot 3043966 while the network raced ~45 blocks past) — then {@code atNumber(N)} still
 * returns our frozen fork's block and would spuriously read ADOPTED. So a non-live follow resolves
 * PENDING, never ADOPTED: a stuck follow can never masquerade as adoption.
 *
 * <p><b>Wiring.</b> It is a {@link BlockSink} on the follow path — every block the {@link
 * NodeFollower} rolls forward advances the observed network frontier ({@link #applyBlock} / {@link
 * #onFollowed}). The producer calls {@link #onForged} the instant it forges. A pending forge is
 * resolved by consulting the local-canonical chain once the network has settled past its slot.
 *
 * <p><b>Log format (stable, greppable, joinable to {@code forge-metrics-<network>.csv} by
 * hash).</b>
 *
 * <pre>
 *   📥 [adoption] our block &lt;N&gt; slot &lt;S&gt; &lt;fullhash&gt; ADOPTED (latency &lt;L&gt;s)
 *   📥 [adoption] our block &lt;N&gt; slot &lt;S&gt; &lt;fullhash&gt; ORPHANED (reorg depth &lt;D&gt;)
 * </pre>
 *
 * where {@code L} = network slots between forging and the settle verdict, and {@code D} = the
 * number of network blocks the follow saw past our block's slot (the chain the network built
 * instead of ours). {@code D} is reported only for ORPHANED — an ADOPTED block's later blocks are
 * its own canonical descendants, not a reorg.
 *
 * <p>Thread-safe: {@link #applyBlock}/{@link #rollbackTo} run on the follow thread, {@link
 * #onForged} on a forge thread. Pending forges live in a {@link ConcurrentHashMap} keyed by hash;
 * the observed network frontier is an {@link AtomicLong}. The local-chain oracle + tip-slot
 * supplier are read-only reads of {@code ChainDb} (lock-free number/tip lookups). Telemetry only —
 * every path is exception-free and never touches ledger/UTxO state, so it composes into the follow
 * sink harmlessly.
 */
public final class ForgeAdoptionTracker implements BlockSink {

  /**
   * How far past our block's slot the network must settle before we read the local-canonical
   * verdict (the FIRST, provisional read).
   */
  static final long DEFAULT_GRACE_SLOTS = 120;

  /**
   * FORGE-5: how many <b>followed blocks</b> the network must build past our slot before a verdict
   * is <em>finalized</em> (the entry stops tracking, no further revision). A density-independent
   * settle measure: the slot-based {@link #DEFAULT_GRACE_SLOTS} is ~6 blocks on preview/preprod but
   * only 1-2 on leios (f=0.05), so a same-height fork battle could still be live at the first
   * resolution — the verdict stays PROVISIONAL and is revised on a reorg until the network is this
   * many blocks past, out of the reorg window. ~10 clears the volatile window on every net;
   * counting blocks (not slots) means a low-density net's large inter-block gaps never finalize
   * prematurely.
   */
  static final int DEFAULT_FINALIZE_BLOCKS = 10;

  /** Backstop cap on tracked pending forges (normally each leaves once its verdict finalizes). */
  private static final int MAX_PENDING = 256;

  private static final HexFormat HEX = HexFormat.of();

  private static final System.Logger LOG =
      System.getLogger(ForgeAdoptionTracker.class.getName());

  /** The pure per-forge verdict. */
  public enum Verdict {
    /** Bean's own settled chain carries our block at its block-number — the network kept it. */
    ADOPTED,
    /**
     * Bean's own settled chain carries a DIFFERENT block at our block-number — the network replaced
     * it.
     */
    ORPHANED,
    /** Not yet decidable — inside the grace window, the follow is wedged, or our chain lacks N. */
    PENDING
  }

  /**
   * How bean's own local-canonical chain relates to a pending forge at its block-number N: does
   * {@code chainDb.atNumber(N)} carry our hash, a different hash, or nothing yet?
   */
  public enum LocalChainMatch {
    /** Our chain carries our forged hash at N — the network kept our block. */
    MATCHES,
    /** Our chain carries a different hash at N — the network replaced our block at that height. */
    DIFFERS,
    /**
     * Our chain has no block at N yet (transient, e.g. just after a deep rollback) — inconclusive.
     */
    ABSENT
  }

  /** Structured verdict event for the per-led-slot adoption ledger. */
  public record AdoptionVerdict(
      long blockNo,
      long slot,
      String hashHex,
      Verdict verdict,
      long latencySlots,
      long reorgDepth) {}

  /**
   * The pure decision, factored out for tests: given whether the network has settled past our
   * block's slot (out of the grace/volatile window), whether the follow is demonstrably live, and
   * how bean's own local-canonical chain relates to our forge at its block-number, decide the
   * verdict. Deterministic and side-effect-free.
   *
   * <ul>
   *   <li>not past grace ⇒ PENDING — never verdict inside the volatile window;
   *   <li>follow not live ⇒ PENDING — a wedged follow's frozen fork can't be trusted (never a
   *       spurious ADOPTED off our own stuck chain);
   *   <li>MATCHES ⇒ ADOPTED; DIFFERS ⇒ ORPHANED; ABSENT ⇒ PENDING (our chain hasn't reached N —
   *       resolve on a later settle).
   * </ul>
   */
  static Verdict decide(boolean pastGrace, boolean followLive, LocalChainMatch localMatch) {
    if (!pastGrace) {
      return Verdict.PENDING;
    }
    if (!followLive) {
      return Verdict.PENDING;
    }
    return switch (localMatch) {
      case MATCHES -> Verdict.ADOPTED;
      case DIFFERS -> Verdict.ORPHANED;
      case ABSENT -> Verdict.PENDING;
    };
  }

  /**
   * The liveness guard: is bean's follow demonstrably tracking the network — its adopted tip within
   * {@link ForgeSyncGate#MAX_SLOTS_BEHIND} slots of the highest followed (network) slot? Reuses the
   * same caught-up threshold the forge loop's {@link ForgeSyncGate} applies, so a wedged follow
   * (bean pinned to its own fork while the network races ahead — the #114 hazard) fails this and
   * the local-canonical oracle is NOT trusted. Both slots are actual block slots
   * (density-independent), so a low-density net's large inter-block gaps never falsely read as
   * "behind". An unknown tip or frontier ({@code Long.MIN_VALUE}) is not trusted.
   */
  static boolean followTrackingNetwork(long beanTipSlot, long networkFrontierSlot) {
    if (beanTipSlot == Long.MIN_VALUE || networkFrontierSlot == Long.MIN_VALUE) {
      return false;
    }
    // Ahead of / level with the frontier is trivially caught up; behind by ≤ threshold is still
    // caught up. Both operands ≥ 0 here (MIN_VALUE excluded above), so the subtraction is safe.
    return networkFrontierSlot - beanTipSlot <= ForgeSyncGate.MAX_SLOTS_BEHIND;
  }

  private final long graceSlots;
  // FORGE-5: the block-count finalization threshold (see DEFAULT_FINALIZE_BLOCKS).
  private final int finalizeBlocks;
  private final Consumer<String> log;
  private final Consumer<AdoptionVerdict> verdictSink;
  // bean's own local-canonical chain: block-number N -> the hash it carries (empty if N absent).
  // In production this is chainDb.atNumber(N).map(StoredBlock::hash) — a lock-free number lookup.
  private final LongFunction<Optional<byte[]>> localChainHashAtNumber;
  // bean's adopted ChainDb tip slot, for the liveness guard (Long.MIN_VALUE when there is no tip).
  private final LongSupplier beanTipSlot;
  // Pending forges awaiting a network verdict, keyed by lowercase hex hash.
  private final Map<String, Pending> pending = new ConcurrentHashMap<>();
  // The highest slot the follow has rolled forward — our proxy for "how far the network has gone".
  private final AtomicLong networkTipSlot = new AtomicLong(Long.MIN_VALUE);

  /** Production with a first-class per-led-slot KPI ledger wired. */
  public ForgeAdoptionTracker(
      ForgeAdoptionLedger ledger,
      LongFunction<Optional<byte[]>> localChainHashAtNumber,
      LongSupplier beanTipSlot) {
    this(
        DEFAULT_GRACE_SLOTS,
        DEFAULT_FINALIZE_BLOCKS,
        System.out::println,
        ledger == null ? null : ledger::onAdoptionVerdict,
        localChainHashAtNumber,
        beanTipSlot);
  }

  /** Test/params seam: injectable grace + log sink + local-chain oracle + tip-slot source. */
  ForgeAdoptionTracker(
      long graceSlots,
      Consumer<String> log,
      LongFunction<Optional<byte[]>> localChainHashAtNumber,
      LongSupplier beanTipSlot) {
    this(graceSlots, DEFAULT_FINALIZE_BLOCKS, log, null, localChainHashAtNumber, beanTipSlot);
  }

  /**
   * Full dependency-injection seam: injectable grace, log sink, structured verdict sink,
   * local-chain oracle and tip-slot source. Public so out-of-package tests (the #151 regression)
   * can drive the verdict off a controlled local-canonical chain. Uses the {@link
   * #DEFAULT_FINALIZE_BLOCKS} finalization threshold.
   */
  public ForgeAdoptionTracker(
      long graceSlots,
      Consumer<String> log,
      Consumer<AdoptionVerdict> verdictSink,
      LongFunction<Optional<byte[]>> localChainHashAtNumber,
      LongSupplier beanTipSlot) {
    this(
        graceSlots, DEFAULT_FINALIZE_BLOCKS, log, verdictSink, localChainHashAtNumber, beanTipSlot);
  }

  /**
   * FORGE-5 full DI seam: as above, but with an injectable {@code finalizeBlocks} threshold — the
   * number of followed blocks past our slot after which the verdict is finalized (no further
   * revision). Public so the FORGE-5 regression can drive the provisional/revise/finalize flow with
   * a controlled block count.
   */
  public ForgeAdoptionTracker(
      long graceSlots,
      int finalizeBlocks,
      Consumer<String> log,
      Consumer<AdoptionVerdict> verdictSink,
      LongFunction<Optional<byte[]>> localChainHashAtNumber,
      LongSupplier beanTipSlot) {
    this.graceSlots = graceSlots;
    this.finalizeBlocks = finalizeBlocks;
    this.log = log;
    this.verdictSink = verdictSink != null ? verdictSink : ignored -> {};
    this.localChainHashAtNumber = localChainHashAtNumber;
    this.beanTipSlot = beanTipSlot;
  }

  /** Register a block we just forged, to be verdicted once the network's choice becomes visible. */
  public void onForged(long blockNo, long slot, byte[] hash) {
    String key = HEX.formatHex(hash);
    pending.put(key, new Pending(blockNo, slot, key));
    if (pending.size() > MAX_PENDING) {
      evictOldest();
    }
    // The network may already have settled past our slot (e.g. a restart mid-run): decide if so.
    sweep();
  }

  // ---- Two feeds of the chain we are FOLLOWING (the network); they advance the observed frontier
  // and trigger a re-read of the local-canonical chain for pending forges ----
  //
  // (1) BlockSink.applyBlock — fires on the multi-peer follow (and single-peer catch-up) as blocks
  //     are ADOPTED into our chain, so it observes the adopted network chain.
  // (2) onFollowed — fires for EVERY block the single-peer NodeFollower fetches, adopted or not.
  //     This matters on a producer stranded on its own fork (task #114): once bean forges, the
  //     network's blocks no longer link to bean's tip, so they never reach the sink — but they are
  //     still fetched/followed, so onFollowed still advances the frontier past our orphaned block.
  //     (When bean is stuck on its own fork the liveness guard then holds the verdict at PENDING.)

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    if (point != null) {
      onFollowed(point.slot(), point.hash());
    }
  }

  @Override
  public void applyBlock(
      LedgerPoint point, byte[] rawBlock, java.util.List<byte[]> endorserBlockTxBodies) {
    if (point != null) {
      onFollowed(point.slot(), point.hash());
    }
  }

  /** Observe one block on the chain we are following (the network), identified by slot + hash. */
  public void onFollowed(long slot, byte[] hash) {
    if (hash == null) {
      return;
    }
    networkTipSlot.accumulateAndGet(slot, Math::max);
    String followedHash = HEX.formatHex(hash);
    // Count this followed block against every pending forge it outran (slot ≥ the forge's slot,
    // excluding the forge itself) — the depth of the chain the network built past ours. Reported
    // only for ORPHANED (an ADOPTED block's later blocks are its own canonical descendants). Cheap:
    // pending is tiny.
    for (Pending p : pending.values()) {
      // ZD157: the single-peer path feeds the SAME block twice (NodeFollower.onFollowed per fetched
      // header, then BlockSink.applyBlock on adoption) — count each distinct block once, or the
      // verdict finalizes at half the designed depth and reorgDepth doubles.
      if (slot >= p.slot && !followedHash.equals(p.hashHex) && p.counted.add(followedHash)) {
        p.competing.incrementAndGet();
      }
    }
    sweep();
  }

  @Override
  public void rollbackTo(LedgerPoint point) {
    // FORGE-5: a follow-side reorg is exactly when bean rolls back off an orphaned block. The
    // local-canonical oracle re-reads the chain on the next sweep and reflects it — and because a
    // verdict is now PROVISIONAL until finalized, a reorg that flips a resolved block's fate
    // REVISES
    // its verdict rather than being ignored (the old first-writer-wins terminal verdict). No state
    // to
    // unwind here; the sweep does the re-read.
  }

  /**
   * FORGE-5: resolve every pending forge the network has now settled past, per the local-canonical
   * chain — emitting the first verdict and <b>revising</b> it if a later reorg flips the answer,
   * until the network has built {@link #finalizeBlocks} blocks past our slot (finalization).
   */
  private void sweep() {
    long tip = networkTipSlot.get();
    if (tip == Long.MIN_VALUE) {
      return;
    }
    boolean live = followTrackingNetwork(beanTipSlot.getAsLong(), tip);
    for (Pending p : pending.values()) {
      boolean pastGrace = tip - graceSlots > p.slot; // tip > p.slot + grace, overflow-safe
      Verdict v = decide(pastGrace, live, classifyLocal(p));
      if (v == Verdict.PENDING) {
        continue; // inside the volatile window / wedged follow / our chain lacks N — nothing yet
      }
      // Emit on the FIRST non-PENDING verdict and on any later CHANGE (a reorg flipped the
      // local-canonical answer). The lastVerdict CAS makes each transition emit exactly once even
      // under concurrent sweeps (applyBlock/onFollowed on the follow thread, onForged on a forge
      // thread) — it replaces the old `pending.remove(...) == null` first-writer guard.
      Verdict prev = p.lastVerdict.get();
      if (prev != v && p.lastVerdict.compareAndSet(prev, v)) {
        emit(p, v, /* revised= */ prev != Verdict.PENDING);
      }
      // Finalize once the network is finalizeBlocks blocks past our slot — the fork is out of the
      // reorg window, so the verdict settles and the entry stops tracking (bounds memory). Counting
      // FOLLOWED BLOCKS (competing), not slots, keeps this density-independent.
      if (p.competing.get() >= finalizeBlocks) {
        pending.remove(p.hashHex);
      }
    }
  }

  /** How bean's own local-canonical chain relates to a pending forge at its block-number. */
  private LocalChainMatch classifyLocal(Pending p) {
    Optional<byte[]> local = localChainHashAtNumber.apply(p.blockNo);
    if (local.isEmpty()) {
      return LocalChainMatch.ABSENT;
    }
    return HEX.formatHex(local.get()).equals(p.hashHex)
        ? LocalChainMatch.MATCHES
        : LocalChainMatch.DIFFERS;
  }

  /**
   * FORGE-5: emit the verdict line + structured event for {@code p}. Called by {@link #sweep} once
   * per verdict <em>transition</em> (guarded by the lastVerdict CAS), so a stable verdict never
   * re-emits and a reorg emits a {@code [revised]} correction. Does NOT remove the entry —
   * finalization (block-count) owns tracking lifecycle.
   */
  private void emit(Pending p, Verdict verdict, boolean revised) {
    long tip = networkTipSlot.get();
    String suffix = revised ? " [revised]" : "";
    if (verdict == Verdict.ADOPTED) {
      long latency = Math.max(0, tip - p.slot);
      log.accept(
          String.format(
              "📥 [adoption] our block %d slot %d %s ADOPTED (latency %ds)%s",
              p.blockNo, p.slot, p.hashHex, latency, suffix));
      emitVerdict(new AdoptionVerdict(p.blockNo, p.slot, p.hashHex, verdict, latency, 0L));
    } else {
      long reorgDepth = p.competing.get();
      log.accept(
          String.format(
              "📥 [adoption] our block %d slot %d %s ORPHANED (reorg depth %d)%s",
              p.blockNo, p.slot, p.hashHex, reorgDepth, suffix));
      emitVerdict(new AdoptionVerdict(p.blockNo, p.slot, p.hashHex, verdict, 0L, reorgDepth));
    }
  }

  private void emitVerdict(AdoptionVerdict verdict) {
    try {
      verdictSink.accept(verdict);
    } catch (RuntimeException e) {
      LOG.log(System.Logger.Level.WARNING, "forge-adoption ledger: verdict sink failed: " + e);
    }
  }

  private void evictOldest() {
    pending.values().stream()
        .min((a, b) -> Long.compare(a.slot, b.slot))
        .ifPresent(oldest -> pending.remove(oldest.hashHex));
  }

  /**
   * A forged block awaiting its network verdict; {@code competing} counts blocks that outran it.
   */
  private static final class Pending {
    final long blockNo;
    final long slot;
    final String hashHex;
    final AtomicLong competing = new AtomicLong(0);
    // ZD157: hashes already counted into `competing` (bounded by finalizeBlocks: the entry is
    // dropped once competing reaches it).
    final java.util.Set<String> counted = java.util.concurrent.ConcurrentHashMap.newKeySet();
    // FORGE-5: the last verdict emitted for this forge (PENDING = none yet). A sweep emits only on
    // a
    // transition (CAS), so a stable verdict never re-emits and a reorg emits one [revised] line.
    final java.util.concurrent.atomic.AtomicReference<Verdict> lastVerdict =
        new java.util.concurrent.atomic.AtomicReference<>(Verdict.PENDING);

    Pending(long blockNo, long slot, String hashHex) {
      this.blockNo = blockNo;
      this.slot = slot;
      this.hashHex = hashHex;
    }
  }
}
