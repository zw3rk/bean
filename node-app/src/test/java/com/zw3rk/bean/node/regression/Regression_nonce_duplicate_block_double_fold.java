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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.HeaderMonitor;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for the live G1 keystone bug: {@link HeaderMonitor#check} must be <b>idempotent per
 * slot</b>. The follow loop can deliver the same block more than once (catch-up→live overlap, batch
 * re-fetch, a roll-forward over already-seen blocks). Without a guard, {@code check} re-folds the
 * duplicate's VRF contribution into the evolving/candidate nonce, <b>double-counting</b> it — which
 * corrupts the next <em>self-evolved</em> epoch nonce η and surfaces as a crypto-only header
 * divergence cascade past the first epoch boundary.
 *
 * <p>Observed live on Preview (2026-06-17): a producer bootstrapped from a snapshot crossed the
 * 1330→1331 boundary and ~82% of epoch-1331 headers failed Praos VRF verification, with 0 forges —
 * three blocks (slots 114957347 / 114960545 / 114962626) had been folded twice while the candidate
 * was still tracking, so η(1331) = candidate ⭒ lastEpochBlock was wrong. Epoch 1330 stayed clean
 * because its η came straight from the snapshot's frozen candidate, not bean's accumulation. The
 * {@code LedgerStateTracker} already had this guard (so the ledger state did not drift); the
 * monitor lacked it.
 *
 * <p>This reproduces the exact observable symptom: fold a span of epoch-0 headers across the 0→1
 * boundary and read the resulting epoch nonce η(1) via the public {@link
 * HeaderMonitor#liveEpochNonce}. A duplicate in the candidate-tracking window must leave η(1)
 * <b>identical</b> to a clean fold.
 */
final class Regression_nonce_duplicate_block_double_fold {

  private static final long PREVIEW_EPOCH = 86_400L; // firstSlotOf(1); candidate freeze at 51840

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A Conway header at {@code slot} with a per-slot-distinct VRF output, genesis prev_hash. */
  private static byte[] header(long slot, byte[] issuerVkey, int vrfFill) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1) // 0 block_number
        .writeUInt(slot) // 1 slot
        .writeNull() // 2 prev_hash (genesis successor)
        .writeBytes(issuerVkey) // 3 issuer cold vkey
        .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(filled(64, vrfFill)) // the VRF output — distinct per block
        .writeBytes(filled(80, 0x44)) // 5 vrf_cert [output, proof]
        .writeUInt(4) // 6 block_body_size
        .writeBytes(filled(32, 0x55)) // 7 block_body_hash
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x66))
        .writeUInt(0) // 8 operational_cert: [hot_vkey, counter, kes_period, sigma]
        .writeUInt(0)
        .writeBytes(filled(64, 0x77))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0) // 9 [protocol_version major, minor]
        .writeBytes(filled(448, 0x88)) // body_signature (KES)
        .toByteArray();
  }

  private static HeaderMonitor monitor() {
    byte[] issuer = filled(32, 0xAB);
    PraosNonces nonces =
        new PraosNonces(
            new Nonce(filled(32, 0x0E)),
            Nonce.NEUTRAL,
            Nonce.NEUTRAL,
            Nonce.NEUTRAL,
            Nonce.NEUTRAL);
    PoolDistribution distr =
        new PoolDistribution(
            List.of(
                new PoolDistribution.PoolStake(
                    Blake2b.hash224(issuer), filled(32, 0x01), 1, 100, 1_000_000)),
            1_000_000);
    return new HeaderMonitor(
        nonces,
        0,
        EpochSchedule.forNetwork("preview"),
        distr,
        Map.of(),
        Ratio.of(1, 20),
        HeaderMonitor.randomnessStabilisationWindow(432), // Preview k = 432
        129_600,
        62);
  }

  @Test
  void regression_aDuplicateBlockDoesNotCorruptTheNextEpochNonce() {
    byte[] issuer = filled(32, 0xAB);

    // Clean fold: three distinct epoch-0 blocks (in the candidate-tracking window), then cross 0→1.
    HeaderMonitor clean = monitor();
    clean.check(header(100, issuer, 0x31));
    clean.check(header(200, issuer, 0x32));
    clean.check(header(300, issuer, 0x33));
    clean.check(header(PREVIEW_EPOCH, issuer, 0x34)); // crosses into epoch 1 → ticks η(1)
    byte[] cleanEta1 = clean.liveEpochNonce();

    // Same span, but slot 200 is delivered TWICE (the live re-delivery the guard must absorb).
    HeaderMonitor dup = monitor();
    dup.check(header(100, issuer, 0x31));
    dup.check(header(200, issuer, 0x32));
    dup.check(header(200, issuer, 0x32)); // DUPLICATE — must be skipped, not re-folded
    dup.check(header(300, issuer, 0x33));
    dup.check(header(PREVIEW_EPOCH, issuer, 0x34));
    byte[] dupEta1 = dup.liveEpochNonce();

    assertArrayEquals(
        cleanEta1,
        dupEta1,
        "a duplicate block in the candidate window must not change the next epoch nonce η —"
            + " re-folding double-counts its VRF contribution");
  }

  @Test
  void positive_distinctBlocksEachAdvanceTheNextEpochNonce() {
    byte[] issuer = filled(32, 0xAB);

    HeaderMonitor twoBlocks = monitor();
    twoBlocks.check(header(100, issuer, 0x31));
    twoBlocks.check(header(200, issuer, 0x32));
    twoBlocks.check(header(PREVIEW_EPOCH, issuer, 0x34));

    HeaderMonitor threeBlocks = monitor();
    threeBlocks.check(header(100, issuer, 0x31));
    threeBlocks.check(header(200, issuer, 0x32));
    threeBlocks.check(header(300, issuer, 0x33)); // a DISTINCT extra block
    threeBlocks.check(header(PREVIEW_EPOCH, issuer, 0x34));

    assertFalse(
        Arrays.equals(twoBlocks.liveEpochNonce(), threeBlocks.liveEpochNonce()),
        "a distinct extra block must fold and change the next epoch nonce η (not be skipped)");
  }
}
