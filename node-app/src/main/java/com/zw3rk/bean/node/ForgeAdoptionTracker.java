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

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Emits a per-forge <b>network adoption verdict</b> — did a block <em>we</em> forged actually make
 * it onto the chain the network settled on, or did the network orphan it?
 *
 * <p><b>Why this can't be read off our own {@code ChainDb}.</b> A producer that has forged a block
 * appends it to its <em>own</em> ChainDb, so {@code chainDb.atNumber(N)} always returns our block —
 * a producer's view of its own fork is unconditionally "adopted", even when the wider network chose
 * a different, longer chain (the task-#114 magic-164 orphaning: bean's ChainDb tip stayed pinned to
 * its own forge at slot 3043966 while the network raced ~45 blocks ahead). The <em>only</em>
 * un-biased "the network took it" signal a node has, absent an external oracle (Koios is not
 * available for a private testnet like magic-164), is this: <b>a block we forged is ADOPTED iff we
 * later follow it back from the upstream</b> — its hash reappears on the network chain we are
 * following. If the network moves on past our block's slot by a grace margin and never re-delivers
 * it, it was ORPHANED.
 *
 * <p><b>Wiring.</b> It is a {@link BlockSink} on the follow path — every block the {@link
 * NodeFollower} rolls forward is the network's chain, so {@link #applyBlock} records each followed
 * hash and advances the observed network tip. The producer calls {@link #onForged} the instant it
 * forges. The two streams are matched by hash: a followed hash that equals a pending forge resolves
 * ADOPTED; a pending forge the network outran by more than {@code graceSlots} resolves ORPHANED.
 *
 * <p><b>Log format (stable, greppable, joinable to {@code forge-metrics-<network>.csv} by hash).</b>
 *
 * <pre>
 *   📥 [adoption] our block &lt;N&gt; slot &lt;S&gt; &lt;fullhash&gt; ADOPTED (latency &lt;L&gt;s)
 *   📥 [adoption] our block &lt;N&gt; slot &lt;S&gt; &lt;fullhash&gt; ORPHANED (reorg depth &lt;D&gt;)
 * </pre>
 *
 * where {@code L} = network slots between forging and following it back, and {@code D} = the number
 * of network blocks the follow saw at slot ≥ our block's slot by the time the verdict fired (how
 * many blocks the network built <em>instead of</em> ours — the depth of the reorg that dropped it).
 *
 * <p>Thread-safe: {@link #applyBlock}/{@link #rollbackTo} run on the follow thread, {@link
 * #onForged} on a forge thread. Pending forges live in a {@link ConcurrentHashMap} keyed by hash;
 * the observed network tip is an {@link AtomicLong}. Telemetry only — every path is exception-free
 * and never touches ledger/UTxO state, so it can be composed into the follow sink harmlessly.
 */
public final class ForgeAdoptionTracker implements BlockSink {

  /** How far past our block's slot the network must advance before we call an absent block orphaned. */
  static final long DEFAULT_GRACE_SLOTS = 120;

  /** Backstop cap on tracked pending forges (normally each leaves on its verdict). */
  private static final int MAX_PENDING = 256;

  private static final HexFormat HEX = HexFormat.of();

  /** The pure per-forge verdict. */
  public enum Verdict {
    /** We followed our own block back from the upstream — the network took it. */
    ADOPTED,
    /** The network advanced past our block's slot by the grace margin without re-delivering it. */
    ORPHANED,
    /** Not yet decidable — the network has not moved far enough past our block's slot. */
    PENDING
  }

  /** Structured verdict event for the per-led-slot adoption ledger. */
  public record AdoptionVerdict(
      long blockNo, long slot, String hashHex, Verdict verdict, long latencySlots, long reorgDepth) {}

  /**
   * The pure decision, factored out for tests: given whether our forged hash has been seen on the
   * followed network chain, our block's slot, the highest network slot followed so far, and the
   * grace margin, decide the verdict. Deterministic and side-effect-free.
   */
  static Verdict decide(
      boolean hashSeenOnNetwork, long forgedSlot, long networkTipSlot, long graceSlots) {
    if (hashSeenOnNetwork) {
      return Verdict.ADOPTED;
    }
    if (networkTipSlot > forgedSlot + graceSlots) {
      return Verdict.ORPHANED;
    }
    return Verdict.PENDING;
  }

  private final long graceSlots;
  private final Consumer<String> log;
  private final Consumer<AdoptionVerdict> verdictSink;
  // Pending forges awaiting a network verdict, keyed by lowercase hex hash.
  private final Map<String, Pending> pending = new ConcurrentHashMap<>();
  // The highest slot the follow has rolled forward — our proxy for "how far the network has gone".
  private final AtomicLong networkTipSlot = new AtomicLong(Long.MIN_VALUE);

  /** Production: default grace, log to stdout (so it lands in node.log beside the ⚒️ forge lines). */
  public ForgeAdoptionTracker() {
    this(DEFAULT_GRACE_SLOTS, System.out::println, null);
  }

  /** Production with a first-class per-led-slot KPI ledger wired. */
  public ForgeAdoptionTracker(ForgeAdoptionLedger ledger) {
    this(DEFAULT_GRACE_SLOTS, System.out::println, ledger == null ? null : ledger::onAdoptionVerdict);
  }

  /** Test/params seam: injectable grace + log sink. */
  ForgeAdoptionTracker(long graceSlots, Consumer<String> log) {
    this(graceSlots, log, null);
  }

  /** Test/params seam: injectable grace, log sink and structured verdict sink. */
  ForgeAdoptionTracker(
      long graceSlots, Consumer<String> log, Consumer<AdoptionVerdict> verdictSink) {
    this.graceSlots = graceSlots;
    this.log = log;
    this.verdictSink = verdictSink != null ? verdictSink : ignored -> {};
  }

  /** Register a block we just forged, to be verdicted once the network's choice becomes visible. */
  public void onForged(long blockNo, long slot, byte[] hash) {
    String key = HEX.formatHex(hash);
    pending.put(key, new Pending(blockNo, slot, key));
    if (pending.size() > MAX_PENDING) {
      evictOldest();
    }
    // The network may already have raced ahead (e.g. a restart mid-run): decide immediately if so.
    sweep();
  }

  // ---- Two feeds of the chain we are FOLLOWING (the network), matched by hash to our forges ----
  //
  // (1) BlockSink.applyBlock — fires on the multi-peer follow (and single-peer catch-up) as blocks
  //     are ADOPTED into our chain, so it observes the adopted network chain.
  // (2) onFollowed — fires for EVERY block the single-peer NodeFollower fetches, adopted or not.
  //     This matters on a producer stranded on its own fork (task #114): once bean forges, the
  //     network's blocks no longer link to bean's tip, so they never reach the sink — but they are
  //     still fetched/followed, so onFollowed still sees the network racing past our orphaned block.
  // Both funnel into observe(); the hash-match verdict is idempotent (first writer wins), so feeding
  // a block through both is harmless.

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
    // Count this followed block against every pending forge it could be competing with (slot ≥ the
    // forge's slot) — the depth of the reorg that would drop that forge. Cheap: pending is tiny.
    for (Pending p : pending.values()) {
      if (slot >= p.slot) {
        p.competing.incrementAndGet();
      }
    }
    // ADOPTED short-circuit: we just followed our own block back from the upstream.
    Pending mine = pending.get(followedHash);
    if (mine != null) {
      resolve(mine, Verdict.ADOPTED);
    }
    sweep();
  }

  @Override
  public void rollbackTo(LedgerPoint point) {
    // A follow-side reorg does not un-see a hash and does not settle an adoption verdict; the
    // hash-match / grace logic already reflects the network's final choice. No-op (telemetry only).
  }

  /** Resolve every pending forge the network has now provably outrun. */
  private void sweep() {
    long tip = networkTipSlot.get();
    if (tip == Long.MIN_VALUE) {
      return;
    }
    for (Pending p : pending.values()) {
      if (decide(false, p.slot, tip, graceSlots) == Verdict.ORPHANED) {
        resolve(p, Verdict.ORPHANED);
      }
    }
  }

  /** Emit the verdict line for {@code p} and stop tracking it. First writer wins (idempotent). */
  private void resolve(Pending p, Verdict verdict) {
    if (pending.remove(p.hashHex) == null) {
      return; // already resolved on another thread
    }
    long tip = networkTipSlot.get();
    if (verdict == Verdict.ADOPTED) {
      long latency = Math.max(0, tip - p.slot);
      log.accept(
          String.format(
              "📥 [adoption] our block %d slot %d %s ADOPTED (latency %ds)",
              p.blockNo, p.slot, p.hashHex, latency));
      emitVerdict(new AdoptionVerdict(p.blockNo, p.slot, p.hashHex, verdict, latency, 0L));
    } else {
      long reorgDepth = p.competing.get();
      log.accept(
          String.format(
              "📥 [adoption] our block %d slot %d %s ORPHANED (reorg depth %d)",
              p.blockNo, p.slot, p.hashHex, reorgDepth));
      emitVerdict(new AdoptionVerdict(p.blockNo, p.slot, p.hashHex, verdict, 0L, reorgDepth));
    }
  }

  private void emitVerdict(AdoptionVerdict verdict) {
    try {
      verdictSink.accept(verdict);
    } catch (RuntimeException e) {
      System.err.println("forge-adoption ledger: verdict sink failed: " + e);
    }
  }

  private void evictOldest() {
    pending.values().stream()
        .min((a, b) -> Long.compare(a.slot, b.slot))
        .ifPresent(oldest -> pending.remove(oldest.hashHex));
  }

  /** A forged block awaiting its network verdict; {@code competing} counts blocks that outran it. */
  private static final class Pending {
    final long blockNo;
    final long slot;
    final String hashHex;
    final AtomicLong competing = new AtomicLong(0);

    Pending(long blockNo, long slot, String hashHex) {
      this.blockNo = blockNo;
      this.slot = slot;
      this.hashHex = hashHex;
    }
  }
}
