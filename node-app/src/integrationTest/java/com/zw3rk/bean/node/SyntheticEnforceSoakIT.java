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
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * <b>Synthetic header-enforce soak</b> — the offline equivalent of the live multi-day soak that
 * gates the HE-A4/HE-A5 header enforce-flip. Rather than wait ~3 days for a live follower to cross
 * ≥3 epoch boundaries, this drives the <b>production</b> {@link HeaderMonitor} in <b>enforce mode</b>
 * over <em>settled</em> blocks at disk speed: the settled chain is canonical, so a thrown {@link
 * HeaderValidationException} is, by definition, a <b>false-reject</b> (a halt on a valid block) — the
 * exact failure the soak insures against.
 *
 * <p>It also injects the one adversarial live-delivery pattern that is invisible to an in-order
 * replay yet caused the real G1 nonce bug: <b>duplicate re-delivery</b>. The live follower re-feeds
 * blocks (catch-up↔live overlap, batch re-fetch); a missing idempotency guard double-folds the VRF
 * into the evolving nonce and corrupts η a boundary later. Here every Nth block is fed twice; the
 * monitor's {@code lastFoldedSlot} guard must neutralise it, so the run stays divergence-free and η
 * stays correct across the boundaries it crosses.
 *
 * <p>Seeded from a real snapshot's {@link SnapshotLoader#loadNonces} (so no from-genesis fold is
 * needed); replays the immutable forward from the snapshot point. Opt-in — skipped unless {@code
 * -Dcardano.bean.soak.snapshot=<dir-or-state-file>} and {@code -Dcardano.bean.soak.immutable=<dir>}
 * resolve, and the pair must straddle ≥3 boundaries (a snapshot well behind the immutable's tip).
 */
final class SyntheticEnforceSoakIT {

  @Test
  void enforceModeNeverFalseRejectsTheCanonicalChainAcrossBoundaries() throws Exception {
    Path snapArg = Path.of(System.getProperty("cardano.bean.soak.snapshot", "/nonexistent"));
    Path immutable = Path.of(System.getProperty("cardano.bean.soak.immutable", "/nonexistent"));
    Path stateFile = Files.isDirectory(snapArg) ? snapArg.resolve("state") : snapArg;
    Assumptions.assumeTrue(
        Files.isRegularFile(stateFile),
        "snapshot state absent (set -Dcardano.bean.soak.snapshot=<dir-or-state>)");
    Assumptions.assumeTrue(
        Files.isDirectory(immutable),
        "immutable DB absent (set -Dcardano.bean.soak.immutable=<dir>)");

    byte[] state = Files.readAllBytes(stateFile);
    long magic = Long.getLong("cardano.bean.soak.magic", 2L); // default Preview
    EpochSchedule epochs = EpochSchedule.forMagic(magic);
    long snapSlot = SnapshotLoader.loadChainPoint(state).slot();
    long snapEpoch = epochs.epochOf(snapSlot);

    // Seed the PRODUCTION HeaderMonitor exactly as the live follower does — from the snapshot's
    // evolved Praos nonces, pool distribution and opcert counters — then turn ENFORCE on.
    PraosNonces nonces = SnapshotLoader.loadNonces(state);
    PoolDistribution distr = SnapshotLoader.loadPoolDistr(state);
    Map<String, Long> ocerts = SnapshotLoader.loadOcertCounters(state);
    long k = HeaderMonitor.securityParam(magic);
    HeaderMonitor monitor =
        new HeaderMonitor(
            nonces,
            snapEpoch,
            epochs,
            distr,
            ocerts,
            HeaderMonitor.MAINNET_ACTIVE_SLOT_COEFF,
            HeaderMonitor.randomnessStabilisationWindow(k),
            HeaderMonitor.SLOTS_PER_KES_PERIOD,
            HeaderMonitor.MAX_KES_EVOLUTIONS);
    // This soak enforces the crypto chain + opcert counters only: it maintains no live ledger
    // state, so there is deliberately no per-epoch σ source. Wire an explicitly-empty source —
    // "no distribution for any epoch, defer leadership" — rather than leaving it UNWIRED, which
    // enforce now refuses loudly past the snapshot epoch (N-MED-05: an unwired source under
    // enforce is a wiring regression, not a degradation to run silently).
    monitor.setLiveDistribution(epoch -> Optional.empty());
    monitor.setEnforce(true); // a failed Praos verify now THROWS — i.e. would halt the follower

    int maxChunks = Integer.getInteger("cardano.bean.soak.chunks", 6000);
    int dupeEvery = Integer.getInteger("cardano.bean.soak.dupeEvery", 50);
    long chunkSlots = 4320; // Preview/Praos chunk span (10·k, k=432); over-reading is harmless
    int startChunk = (int) Math.max(0, snapSlot / chunkSlots - 1);

    long checked = 0;
    long dupesInjected = 0;
    byte[] prevHeader = null;
    long lastEpoch = snapEpoch;
    long boundariesCrossed = 0;

    outer:
    for (int c = startChunk; c < startChunk + maxChunks; c++) {
      Path chunk = immutable.resolve(String.format("%05d.chunk", c));
      if (!Files.isRegularFile(chunk)) {
        break;
      }
      for (ImmutableChunk.Block raw : ImmutableChunk.blocks(Files.readAllBytes(chunk))) {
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
        // Inject the adversarial duplicate: re-feed the SAME header. The lastFoldedSlot guard must
        // skip it (no double-fold, no throw); without the guard η would corrupt a boundary later.
        if (checked % dupeEvery == 0) {
          monitor.check(header);
          dupesInjected++;
        }
        // And occasionally re-feed the PREVIOUS header (an out-of-order re-delivery).
        if (prevHeader != null && checked % (dupeEvery * 3L) == 0) {
          monitor.check(prevHeader);
          dupesInjected++;
        }
        prevHeader = header;
        if (boundariesCrossed >= Integer.getInteger("cardano.bean.soak.boundaries", 1000)) {
          break outer;
        }
      }
    }

    System.out.printf(
        "[synthetic-soak] enforce-mode: %d headers across %d boundaries, %d duplicates injected, "
            + "divergences=%d (0 = no false-reject of the canonical chain)%n",
        checked, boundariesCrossed, dupesInjected, monitor.divergenceCount());
    assertTrue(checked > 0, "replayed at least one post-snapshot Conway header");
    assertTrue(boundariesCrossed >= 3, "the soak crossed ≥3 epoch boundaries (needs an early snapshot)");
    assertTrue(dupesInjected > 0, "exercised the duplicate-redelivery idempotency guard");
    assertEquals(
        0,
        monitor.divergenceCount(),
        "enforce mode must not reject any header on the canonical chain (0 false-rejects)");
  }
}
