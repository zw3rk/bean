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

import com.zw3rk.bean.node.ForgeAdoptionTracker.AdoptionVerdict;
import com.zw3rk.bean.node.ForgeAdoptionTracker.Verdict;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.LongFunction;

/**
 * Poison containment + self-detection for the forge (the 2026-08-28 magic-164 orphan run: 19
 * consecutive self-forged blocks orphaned over 8.5 h because every non-empty body carried a mempool
 * residue of transactions already mined — or conflicted — on the canonical chain, invisible to
 * bean's own diverged ledger view; RCA {@code scratchpad/leios-orphan-run.md}).
 *
 * <p><b>What it watches.</b> The {@link ForgeAdoptionTracker} verdict stream, joined with the
 * per-forge body manifest ({@link #onForged}) and bean's local-canonical chain (the winner block's
 * slot at our orphaned height). The network's own adoption behaviour is the only oracle bean has
 * for "this body is refused": the mempool cannot see the poison (it revalidates against bean's own
 * ledger view — when THAT view is the diverged party, every local re-check happily keeps the
 * residue), so containment must key off what the network does, never off what bean believes.
 *
 * <p><b>The strike rule — what counts as evidence of refusal.</b> A strike is charged to every
 * rider of an orphaned block only when the orphan is <b>refusal-shaped</b>: the canonical chain
 * carries a block at OUR height whose slot is more than {@link #TIEBREAK_WINDOW_SLOTS} past ours.
 * Then the network demonstrably sat at height N−1 with our block available and built a competitor
 * rather than extend us — the 2026-08-28 winners were +10/+25/+36/+62 slots late. The shapes that
 * are honest bad luck never strike:
 *
 * <ul>
 *   <li>a same-height winner within the VRF-tiebreak window ({@code ChainOrder} {@code
 *       Restricted(5)}) — a slot battle we can lose with a perfectly good body;
 *   <li>an unresolvable winner (our chain has no block at that height yet) — no evidence;
 *   <li>an empty body — nothing rode, nothing to bench (that class is propagation, not poison).
 * </ul>
 *
 * <p><b>What a bench means — deliberately weak.</b> {@link #STRIKE_THRESHOLD} refusal-shaped
 * strikes bench a transaction: it is excluded from bodies WE forge until its release slot. It is
 * <b>not dropped</b>: it stays in the mempool, keeps re-validating, keeps being announced over
 * tx-submission to every peer — any other producer can still mine it, and adoption of a block
 * carrying it clears its strikes entirely (mined transactions need no bench). A false-positive
 * bench therefore costs a legitimate transaction only a delay in OUR blocks while the network keeps
 * every other path to inclusion open, which is what makes the deliberately small threshold safe. An
 * adversary who wants to bench a victim transaction must repeatedly orphan bean's blocks at the
 * fork level — a capability that already implies full censorship of everything bean forges, so the
 * bench grants no new power.
 *
 * <p><b>Recovery is automatic and unconditional.</b> Every bench expires ({@link #BENCH_BASE_SLOTS}
 * doubling per repeat offence, capped at {@link #BENCH_MAX_SLOTS}), after which the transaction is
 * retried in the next body. The release slot carries a per-transaction deterministic stagger
 * (derived from the txid) so a benched cohort returns SPREAD OUT rather than as one block —
 * successive retries then carry different subsets, and the network's verdicts on those bodies
 * separate the poisoned from the merely unlucky with no orchestration (group testing by jitter).
 * The mempool TTL remains the terminal backstop: residue that never lands ages out entirely.
 *
 * <p><b>Self-detection (defect B) is always on.</b> Whether or not body filtering is enabled, a run
 * of consecutive non-empty ORPHANED verdicts raises a loud {@code [forge-poison]} alarm at {@link
 * #ALARM_RUN_START} and again at every doubling — a producer must never again fail silently for 8.5
 * hours. Detection and containment are separately wired: construction always detects; the
 * forge-side filter is opt-in ({@code -Dcardano.bean.forge.poisonBench=true}, the {@code
 * emptyOnUnreconciled} landing pattern), so default behaviour is byte-for-byte unchanged.
 *
 * <p><b>Liveness ordering.</b> With the filter on, body selection degrades along: poison-free body
 * → clean subset → empty body — never "no block". The empty-body floor is the existing {@code
 * composeMempoolReadiness} contract (commit {@code 14ea70598}): an empty body is valid against any
 * tip.
 *
 * <p>Thread-safe: {@link #onForged} runs on a forge thread, {@link #onVerdict} on the follow
 * thread, {@link #isBenched} on a forge thread. Mutation is monitor-guarded; {@link #isBenched}
 * reads a {@link ConcurrentHashMap} lock-free (T22 — the forge read path must never block).
 * Telemetry + body-selection only: never touches ledger, mempool or chain state.
 */
public final class ForgePoisonBench {

  /** Refusal-shaped strikes that bench a rider. Two, because one refusal can still be noise. */
  static final int STRIKE_THRESHOLD = 2;

  /**
   * The VRF-tiebreak window ({@code VrfTiebreakerFlavor.Restricted(5)}, the deployed Conway+ chain
   * order): a same-height winner within this many slots of ours is an honest slot battle, not a
   * refusal — it never strikes.
   */
  static final long TIEBREAK_WINDOW_SLOTS = 5;

  /** First bench length (slots); doubles per repeat offence. ~15 min at one-second slots. */
  static final long BENCH_BASE_SLOTS = 900;

  /** Bench length cap (slots). ~6 h at one-second slots; the mempool TTL is the terminal bound. */
  static final long BENCH_MAX_SLOTS = 21_600;

  /** Consecutive non-empty orphans that first raise the alarm; re-raised at every doubling. */
  static final int ALARM_RUN_START = 3;

  /** Forged-body manifests kept for verdict joins (verdicts finalize within ~10 blocks). */
  private static final int RECENT_FORGES = 32;

  /** Strike entries idle longer than this (slots) are pruned — a day at one-second slots. */
  private static final long STRIKE_IDLE_PRUNE_SLOTS = 86_400;

  /** Riders named in one bench log line before eliding (full counts always logged). */
  private static final int LOG_SAMPLE = 8;

  private static final HexFormat HEX = HexFormat.of();

  /** One transaction's standing: refusal strikes so far, bench release, and last activity. */
  private record Strike(int count, long benchedUntilSlot, long lastStrikeSlot) {}

  /** One forged block's manifest while its verdict can still arrive or be revised. */
  private static final class Manifest {
    final long slot;
    final List<String> riders; // tx ids, hex
    Verdict last = Verdict.PENDING;

    Manifest(long slot, List<String> riders) {
      this.slot = slot;
      this.riders = riders;
    }
  }

  private final LongFunction<OptionalLong> canonicalSlotAtNumber;
  private final Consumer<String> log;

  /** Manifest per forged block hash, insertion-ordered, capped at {@link #RECENT_FORGES}. */
  private final LinkedHashMap<String, Manifest> recentForges =
      new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Manifest> eldest) {
          return size() > RECENT_FORGES;
        }
      };

  /** txid hex → standing. Read lock-free by the forge filter; mutated under the monitor. */
  private final ConcurrentHashMap<String, Strike> strikes = new ConcurrentHashMap<>();

  /**
   * Bumped before AND after every mutation of {@link #strikes} (see {@link #onVerdict}). The forge
   * body pre-build keys on it: a body packed ahead of the slot is reused only if no verdict landed
   * since, so the bench is still judged as of the slot. Bumping on both sides closes the window in
   * which a pre-build reads a half-applied mutation under an already-bumped generation.
   */
  private volatile long generation;

  private int consecutiveNonEmptyOrphans;
  private int nextAlarmAt = ALARM_RUN_START;

  /**
   * @param canonicalSlotAtNumber the local-canonical chain's slot at a block number (production:
   *     {@code chainDb.atNumber(n)}) — resolves the winner that replaced an orphaned forge
   * @param log alarm/bench sink (production: {@code System.out::println}, matching the tracker)
   */
  public ForgePoisonBench(LongFunction<OptionalLong> canonicalSlotAtNumber, Consumer<String> log) {
    this.canonicalSlotAtNumber = canonicalSlotAtNumber;
    this.log = log;
  }

  /** Record the body manifest of a just-forged block (the txids it actually carried). */
  public synchronized void onForged(long blockNo, long slot, byte[] hash, List<byte[]> txIds) {
    List<String> riders = txIds.stream().map(HEX::formatHex).toList();
    recentForges.put(HEX.formatHex(hash), new Manifest(slot, riders));
  }

  /** Consume one adoption-verdict transition from the {@link ForgeAdoptionTracker} stream. */
  public synchronized void onVerdict(AdoptionVerdict verdict) {
    Manifest m = recentForges.get(verdict.hashHex());
    if (m == null || m.last == verdict.verdict()) {
      return; // untracked (evicted manifest) or a duplicate emission — never double-account
    }
    m.last = verdict.verdict();
    generation++; // monitor-guarded writer; volatile for the lock-free reader
    try {
      switch (verdict.verdict()) {
        case ORPHANED -> onOrphaned(verdict, m);
        case ADOPTED -> onAdopted(m);
        case PENDING -> {} // the tracker never emits PENDING; tolerate it
      }
    } finally {
      generation++;
    }
  }

  /**
   * A counter that moves whenever {@link #isBenched} may have started answering differently (every
   * verdict that mutates the strikes). Lock-free. Expiry by the passing of the release slot needs
   * no bump: {@code isBenched} is judged at the caller's target slot, which a pre-build already
   * pins.
   */
  public long generation() {
    return generation;
  }

  private void onOrphaned(AdoptionVerdict verdict, Manifest m) {
    if (m.riders.isEmpty()) {
      return; // empty body: the propagation class — no riders, no poison evidence
    }
    consecutiveNonEmptyOrphans++;
    if (consecutiveNonEmptyOrphans == nextAlarmAt) {
      nextAlarmAt *= 2;
      log.accept(
          String.format(
              "🚨 [forge-poison] %d consecutive non-empty self-forged blocks ORPHANED — the"
                  + " network is refusing our bodies (latest block %d slot %d, %d rider tx(s));"
                  + " check the mempool residue against the canonical chain",
              consecutiveNonEmptyOrphans, verdict.blockNo(), verdict.slot(), m.riders.size()));
    }
    OptionalLong winner = canonicalSlotAtNumber.apply(verdict.blockNo());
    if (winner.isEmpty() || winner.getAsLong() <= verdict.slot() + TIEBREAK_WINDOW_SLOTS) {
      return; // unprovable or an honest tiebreak-window battle — never a strike
    }
    long reference = winner.getAsLong();
    int benched = 0;
    for (String txId : m.riders) {
      Strike prev = strikes.get(txId);
      int count = prev == null ? 1 : prev.count() + 1;
      long until = 0;
      if (count >= STRIKE_THRESHOLD) {
        long backoff =
            Math.min(BENCH_BASE_SLOTS << Math.min(count - STRIKE_THRESHOLD, 30), BENCH_MAX_SLOTS);
        until = reference + backoff + stagger(txId);
        benched++;
      }
      strikes.put(txId, new Strike(count, until, reference));
    }
    if (benched > 0) {
      String sample =
          m.riders.stream()
              .filter(this::currentlyAboveThreshold)
              .limit(LOG_SAMPLE)
              .map(id -> id.substring(0, Math.min(8, id.length())))
              .reduce((a, b) -> a + "," + b)
              .orElse("");
      log.accept(
          String.format(
              "⛔ [forge-poison] benched %d tx(s) after a refusal-shaped orphan of block %d"
                  + " (winner slot +%d past ours): %s%s — benched txs stay in the mempool and"
                  + " keep relaying; only OUR bodies exclude them until their release slot",
              benched,
              verdict.blockNo(),
              reference - verdict.slot(),
              sample,
              benched > LOG_SAMPLE ? ",…" : ""));
    }
    if (strikes.size() > 4_096) {
      strikes
          .entrySet()
          .removeIf(e -> e.getValue().lastStrikeSlot() < reference - STRIKE_IDLE_PRUNE_SLOTS);
    }
  }

  private void onAdopted(Manifest m) {
    // Only a NON-EMPTY adoption is a body verdict: an adopted empty block proves propagation, not
    // body acceptance, and the incident interleaved exactly such empty adoptions between refused
    // bodies (83808/83874/83937) — resetting on them would let a poison regime alternating
    // empty-adopted / retry-orphaned mask the alarm forever. Empty verdicts are neutral either way
    // (an empty orphan never increments the run, see onOrphaned).
    if (!m.riders.isEmpty()) {
      consecutiveNonEmptyOrphans = 0;
      nextAlarmAt = ALARM_RUN_START;
    }
    // Every rider is mined (or, on a revision, provably acceptable): its strikes are void.
    for (String txId : m.riders) {
      strikes.remove(txId);
    }
  }

  private boolean currentlyAboveThreshold(String txId) {
    Strike s = strikes.get(txId);
    return s != null && s.count() >= STRIKE_THRESHOLD;
  }

  /**
   * Whether {@code txId} is benched for a body forged at {@code slot}. Lock-free (forge path).
   * Expiry is the comparison itself — a past release slot simply stops excluding.
   */
  public boolean isBenched(byte[] txId, long slot) {
    Strike s = strikes.get(HEX.formatHex(txId));
    return s != null && s.count() >= STRIKE_THRESHOLD && slot < s.benchedUntilSlot();
  }

  /** The current consecutive non-empty-orphan run (test/telemetry seam). */
  synchronized int consecutiveNonEmptyOrphans() {
    return consecutiveNonEmptyOrphans;
  }

  /** A transaction's bench release slot, 0 when not benched (test seam). */
  long benchedUntil(byte[] txId) {
    Strike s = strikes.get(HEX.formatHex(txId));
    return s == null ? 0 : s.benchedUntilSlot();
  }

  /**
   * Deterministic per-transaction stagger in {@code [0, BENCH_BASE_SLOTS)}: a benched cohort
   * returns spread out, so retries probe subsets instead of re-forging the identical body.
   */
  private static long stagger(String txIdHex) {
    return Math.floorMod(txIdHex.hashCode(), (int) BENCH_BASE_SLOTS);
  }
}
