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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Regression for #124 (RCA: lode/research/consensus/forge-on-fork-stall.md). The producer's
 * per-slot {@code mayForge} reads every peer's candidate tip ({@code
 * CandidateRegistry.candidateTips → CandidateFragment.tip}, ×20 pools) — and {@code
 * candidateTips()} holds the registry monitor while doing so. {@link CandidateFragment#tip} used to
 * be {@code synchronized} on the fragment, which {@link CandidateFragment#extend} holds across
 * {@code verifier.verify} (header VRF/KES). A peer in a catch-up burst rapid-firing {@code
 * extend()} thus starved {@code tip()}; since candidateTips held the registry lock meanwhile,
 * <b>all 20 forge threads + selection froze</b> on the registry monitor — proven by jstack and live
 * leaps of 48–188 slots.
 *
 * <p>The fix publishes the tip to a volatile that {@code tip()} reads LOCK-FREE. This pins it:
 * while a writer holds the fragment monitor inside a slow {@code extend()}, a concurrent {@code
 * tip()} returns the last published tip <em>immediately</em> — it does not block the monitor hold.
 */
final class Regression_124_candidate_tip_lock_free {

  private static final byte[] ANCHOR = filled(32, 0x01);

  @Test
  void tipDoesNotBlockBehindASlowExtend() throws Exception {
    long holdMillis = 1_500;
    CountDownLatch inVerify = new CountDownLatch(1);
    BlockHeader h0 = header(1, 10, ANCHOR, 1);
    BlockHeader h1 = header(2, 11, hashOf(h0), 2);

    // The verifier sleeps (inside extend(), holding the fragment monitor) only for h1 — modelling a
    // slow header VRF/KES validation during a peer's catch-up burst.
    CandidateFragment frag =
        new CandidateFragment(
            ANCHOR,
            h -> {
              if (h.blockNo() == 2) {
                inVerify.countDown();
                try {
                  Thread.sleep(holdMillis);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
              }
              return true;
            },
            100);
    assertTrue(frag.extend(h0), "h0 admitted (fast) — the published tip is now h0");

    Thread writer = new Thread(() -> frag.extend(h1), "slow-extend");
    writer.start();
    assertTrue(
        inVerify.await(2, TimeUnit.SECONDS),
        "writer is inside extend()'s verify, holding the monitor");

    long t0 = System.nanoTime();
    Optional<SelectView> tip = frag.tip(); // must NOT block behind the writer's monitor hold
    long elapsedMillis = (System.nanoTime() - t0) / 1_000_000;

    assertTrue(tip.isPresent(), "tip() returns the last published tip (h0), lock-free");
    assertTrue(
        elapsedMillis < holdMillis / 2,
        "tip() returned in "
            + elapsedMillis
            + " ms while extend() held the monitor "
            + holdMillis
            + " ms — it is lock-free; pre-#124 it blocked the full hold and froze every forge"
            + " thread (via candidateTips holding the registry lock)");
    writer.join();
  }

  // ── header helpers, mirroring CandidateFragmentTest ──

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static BlockHeader header(long blockNo, long slot, byte[] prevHash, int seed) {
    byte[] raw = new byte[] {(byte) seed, (byte) (seed >> 8), (byte) blockNo, (byte) slot};
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        blockNo,
        slot,
        prevHash,
        filled(28, 0x11),
        filled(64, 0x33),
        1L,
        filled(32, 0x44),
        0L,
        9L,
        0L,
        raw);
  }

  private static byte[] hashOf(BlockHeader h) {
    return Blake2b.hash256(h.rawHeader());
  }
}
