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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * <b>HE-E5 — the synthetic MAINNET header-enforce soak.</b> The mainnet-parameterized
 * generalization of {@link SyntheticEnforceSoakIT}: it drives the <b>production {@link
 * HeaderMonitor} in enforce mode</b> over <em>settled mainnet</em> header history at disk speed, so
 * a thrown {@link HeaderValidationException} is — because settled mainnet history is canonical — by
 * definition a <b>false-reject</b> (a halt on a valid block). This is the offline accept-side gate
 * that must be green before the mainnet enforce flip (HE-E6), per {@code
 * lode/runbooks/enforcement-flips.md} §5 and §0.1 ("synthesize the soak first").
 *
 * <p>Mainnet parameters (vs the Preview template): magic 764824073, k = 2160 (so the
 * randomness-stabilisation window ⌈4k/f⌉ = 80k = 172800), and the <b>Byron-prefix</b> epoch
 * schedule ({@link EpochSchedule#forMagic}(764824073): 208 Byron epochs, then 432000-slot Shelley
 * epochs from slot 4492800). The immutable chunk span is 10·k = 21600 slots (uniform across
 * mainnet's Byron and Shelley+ eras, since Byron's 21600-slot epochs are one chunk each), which
 * fixes the Preview-only {@code chunkSlots = 4320} the template hard-codes.
 *
 * <p><b>Injected adversarial live-delivery patterns</b> (the ones a live follower produces that an
 * in-order replay would miss):
 *
 * <ul>
 *   <li><b>(a) duplicate re-delivery</b> — every Nth header is fed twice (catch-up↔live overlap,
 *       batch re-fetch). The monitor's forward-only {@code lastFoldedSlot} guard must drop it; η
 *       must be byte-unchanged (asserted directly on {@link HeaderMonitor#nonces()}). This is the
 *       G1 double-fold class.
 *   <li><b>(b) out-of-order re-delivery</b> — an already-folded earlier header is re-fed; the guard
 *       must drop it (slot &lt; lastFoldedSlot).
 *   <li><b>(c) rollback-window re-delivery</b> — every Mth header, a contiguous window of the most
 *       recently folded canonical headers is re-delivered in order, simulating a follower
 *       re-delivering a window after a rollback. Each must be dropped by the guard and leave η
 *       unchanged.
 * </ul>
 *
 * <p><b>Coverage caveat (honest scope of this IT).</b> A settled ImmutableDB holds only the
 * <em>canonical</em> chain, so pattern (c) can only re-deliver canonical headers — which the guard
 * correctly drops (they were already folded), giving 0 false-rejects. It therefore proves the guard
 * neutralizes canonical duplicate/out-of-order/rollback re-delivery, but it does <b>not</b>
 * exercise a genuine <b>divergent sibling branch</b> folded then orphaned inside the candidate
 * window (the real #198 reorg). That corruption is not reconstructable from settled history alone;
 * it is demonstrated by construction — and shown to be an <b>open HeaderMonitor gap</b> needing the
 * {@code GenesisVrfReplay.State} undo-log — in {@link SyntheticMainnetEtaPredicateTest} ({@code
 * candidateWindowReorgCorruptsEtaUnderForwardOnlyGuardButNotUnderUndoLog}). See the #198 RCA {@code
 * lode/reports/2026-07-18-leios-ep17-eta-divergence-rca.md} §"Same-class exposure".
 *
 * <p>Opt-in — skipped unless a mainnet Mithril snapshot state file and a synced mainnet ImmutableDB
 * resolve (the operator resource; no local box is contacted): {@code
 * -Dcardano.bean.soak.mainnet.snapshot=<dir-or-state-file>} and {@code
 * -Dcardano.bean.soak.mainnet.immutable=<dir>}. The pair should straddle ≥1 full mainnet epoch
 * boundary (a snapshot at least one 5-day epoch behind the immutable's tip). This is the
 * non-synthesizable residue of HE-E5 — the real KES/VRF/opcert crypto {@link
 * SyntheticMainnetEtaPredicateTest} cannot fabricate.
 */
final class SyntheticMainnetEnforceSoakIT {

  private static final long MAINNET_MAGIC = 764_824_073L;

  @Test
  void enforceModeNeverFalseRejectsMainnetHistoryAcrossBoundaries() throws Exception {
    Path snapArg =
        Path.of(System.getProperty("cardano.bean.soak.mainnet.snapshot", "/nonexistent"));
    Path immutable =
        Path.of(System.getProperty("cardano.bean.soak.mainnet.immutable", "/nonexistent"));
    Path stateFile = Files.isDirectory(snapArg) ? snapArg.resolve("state") : snapArg;
    Assumptions.assumeTrue(
        Files.isRegularFile(stateFile),
        "mainnet snapshot state absent (set -Dcardano.bean.soak.mainnet.snapshot=<dir-or-state>)");
    Assumptions.assumeTrue(
        Files.isDirectory(immutable),
        "mainnet immutable DB absent (set -Dcardano.bean.soak.mainnet.immutable=<dir>)");

    byte[] state = Files.readAllBytes(stateFile);
    EpochSchedule epochs = EpochSchedule.forMagic(MAINNET_MAGIC);
    long snapSlot = SnapshotLoader.loadChainPoint(state).slot();
    long snapEpoch = epochs.epochOf(snapSlot);

    // Seed the PRODUCTION HeaderMonitor exactly as the live follower does — from the snapshot's
    // evolved Praos nonces, pool distribution and opcert counters — then turn ENFORCE on.
    PraosNonces nonces = SnapshotLoader.loadNonces(state);
    PoolDistribution distr = SnapshotLoader.loadPoolDistr(state);
    Map<String, Long> ocerts = SnapshotLoader.loadOcertCounters(state);
    long k = HeaderMonitor.securityParam(MAINNET_MAGIC); // 2160
    HeaderMonitor monitor =
        new HeaderMonitor(
            nonces,
            snapEpoch,
            epochs,
            distr,
            ocerts,
            HeaderMonitor.MAINNET_ACTIVE_SLOT_COEFF,
            HeaderMonitor.randomnessStabilisationWindow(k), // 172800
            HeaderMonitor.SLOTS_PER_KES_PERIOD,
            HeaderMonitor.MAX_KES_EVOLUTIONS);
    // This soak enforces the crypto chain + opcert counters only: it maintains no live ledger
    // state, so there is deliberately no per-epoch σ source. Wire an explicitly-empty source —
    // "no distribution for any epoch, defer leadership" — rather than leaving it UNWIRED, which
    // enforce now refuses loudly past the snapshot epoch (N-MED-05: an unwired source under
    // enforce is a wiring regression, not a degradation to run silently).
    monitor.setLiveDistribution(epoch -> Optional.empty());
    monitor.setEnforce(true); // a failed Praos verify now THROWS — i.e. would halt the follower

    int maxChunks = Integer.getInteger("cardano.bean.soak.mainnet.chunks", 20_000);
    int dupeEvery = Integer.getInteger("cardano.bean.soak.mainnet.dupeEvery", 50);
    int rollbackEvery = Integer.getInteger("cardano.bean.soak.mainnet.rollbackEvery", 400);
    int rollbackDepth = Integer.getInteger("cardano.bean.soak.mainnet.rollbackDepth", 24);
    int requiredBoundaries = Integer.getInteger("cardano.bean.soak.mainnet.boundaries", 1);
    long chunkSlots = 10 * k; // 21600 — mainnet immutable chunk span (uniform Byron + Shelley+)
    // Start a few chunks before the snapshot's chunk so no post-snapshot block is missed
    // (over-reading is harmless — blocks at or before snapSlot are skipped). Overridable.
    int estStart = (int) Math.max(0, snapSlot / chunkSlots - 3);
    int startChunk = Integer.getInteger("cardano.bean.soak.mainnet.startChunk", estStart);

    long checked = 0;
    long dupesInjected = 0;
    long rollbackReplays = 0;
    long lastEpoch = snapEpoch;
    long boundariesCrossed = 0;
    byte[] prevHeader = null;
    Deque<byte[]> recent = new ArrayDeque<>(); // ring buffer of recent folded headers

    outer:
    for (int c = startChunk; c < startChunk + maxChunks; c++) {
      Path chunk = immutable.resolve(String.format("%05d.chunk", c));
      if (!Files.isRegularFile(chunk)) {
        break;
      }
      Iterable<ImmutableChunk.Block> blocks;
      try {
        blocks = ImmutableChunk.blocks(Files.readAllBytes(chunk));
      } catch (RuntimeException byronChunk) {
        continue; // a Byron-era chunk the segwit reader can't iterate — Byron has no Praos header
      }
      for (ImmutableChunk.Block raw : blocks) {
        BlockView view = BlockView.decode(raw.raw());
        if (!view.isConway()) {
          continue; // the production header monitor validates Praos/Conway headers
        }
        byte[] header = view.headerCbor();
        long slot = PraosHeader.decode(header).slot();
        if (slot <= snapSlot) {
          continue; // only blocks after the snapshot point evolve from this seed
        }
        long epoch = epochs.epochOf(slot);
        if (epoch > lastEpoch) {
          boundariesCrossed += (epoch - lastEpoch);
          lastEpoch = epoch;
        }
        // In enforce mode a false verify throws HeaderValidationException → the test fails (a halt
        // on the canonical chain). 0 throws across the window is the accept gate.
        monitor.check(header);
        checked++;

        recent.addLast(header);
        while (recent.size() > rollbackDepth) {
          recent.removeFirst();
        }

        // (a) duplicate re-delivery — re-feed the SAME header; the guard must drop it, η unchanged.
        if (checked % dupeEvery == 0) {
          PraosNonces before = monitor.nonces();
          monitor.check(header);
          assertNoncesEqual(before, monitor.nonces(), "duplicate re-delivery must not evolve η");
          dupesInjected++;
        }
        // (b) out-of-order re-delivery — re-feed the PREVIOUS header (slot < lastFoldedSlot).
        if (prevHeader != null && checked % (dupeEvery * 3L) == 0) {
          PraosNonces before = monitor.nonces();
          monitor.check(prevHeader);
          assertNoncesEqual(before, monitor.nonces(), "out-of-order re-delivery must not evolve η");
          dupesInjected++;
        }
        // (c) rollback-window re-delivery — re-feed the whole recent window in order (a follower
        // re-delivering the sibling window after a rollback). All canonical ⇒ all dropped, η fixed.
        if (checked % rollbackEvery == 0) {
          PraosNonces before = monitor.nonces();
          for (byte[] h : recent) {
            monitor.check(h);
          }
          assertNoncesEqual(
              before, monitor.nonces(), "rollback-window re-delivery must not evolve η");
          rollbackReplays++;
        }
        prevHeader = header;
        if (boundariesCrossed >= Integer.getInteger("cardano.bean.soak.mainnet.stopAt", 1000)) {
          break outer;
        }
      }
    }

    System.out.printf(
        "[synthetic-mainnet-soak] enforce-mode: %d mainnet headers across %d boundaries, %d"
            + " duplicates + %d rollback-window replays injected, divergences=%d (0 = no"
            + " false-reject of canonical mainnet history)%n",
        checked, boundariesCrossed, dupesInjected, rollbackReplays, monitor.divergenceCount());
    assertTrue(checked > 0, "replayed at least one post-snapshot Conway header (mainnet)");
    assertTrue(
        boundariesCrossed >= requiredBoundaries,
        "the soak crossed ≥"
            + requiredBoundaries
            + " mainnet epoch boundary (needs a snapshot ≥1 epoch behind the immutable's tip)");
    assertTrue(dupesInjected > 0, "exercised the duplicate/out-of-order idempotency guard");
    assertEquals(
        0,
        monitor.divergenceCount(),
        "enforce mode must not reject any header on canonical mainnet history (0 false-rejects)");
  }

  private static void assertNoncesEqual(PraosNonces a, PraosNonces b, String why) {
    assertTrue(Arrays.equals(a.epoch().value(), b.epoch().value()), why + " [epoch]");
    assertTrue(Arrays.equals(a.evolving().value(), b.evolving().value()), why + " [evolving]");
    assertTrue(Arrays.equals(a.candidate().value(), b.candidate().value()), why + " [candidate]");
    assertTrue(Arrays.equals(a.lab().value(), b.lab().value()), why + " [lab]");
    assertTrue(
        Arrays.equals(a.lastEpochBlock().value(), b.lastEpochBlock().value()),
        why + " [lastEpochBlock]");
  }
}
