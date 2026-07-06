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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for task #164 (FT1) — the per-slot 🎲 forge-decision log ({@code
 * -Dbean.forge.log.decisions}) must not be MEASURED as part of the forge {@code vrf} stage.
 *
 * <p>Before the fix the {@code if (LOG_DECISIONS) { … sigmaStr(σ) … leaderFraction(vrfOutput) …
 * System.out.printf(…) }} block ran <em>between</em> the {@code t0} and {@code tVrf} nanotime
 * samples that define the vrf stage ({@link ForgeLoop.StageTiming#vrfNanos()}). So with the flag
 * on, the BigDecimal σ divide, the BigInteger→double leader-fraction over the 64-byte VRF output,
 * and a synchronized {@code PrintStream} write were all charged to {@code vrf_ms} — the ~0.4–2.7 ms
 * preprod/preview reading that looked like a #129 VRF-cache miss but was a pure observer effect
 * (the cache hits 87/87). leios, which omits the flag, read ~0.03 ms.
 *
 * <p>The fix samples {@code tVrf} <b>before</b> the decision log and routes the emit through the
 * async {@link ForgeTelemetrySink} drain (exactly as the post-append ⚒️ forge log already is),
 * computing sigmaStr/leaderFraction inside the deferred task. So the vrf stage reflects only the
 * leadership evaluation, and the printf leaves the block-producer thread.
 */
final class Regression_164_vrf_timing_excludes_decision_log {

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // Preview

  /** A {@link ForgeTelemetrySink} that captures submitted tasks WITHOUT running them. */
  private static final class RecordingSink implements ForgeTelemetrySink {
    final List<Runnable> tasks = Collections.synchronizedList(new ArrayList<>());

    @Override
    public void submit(Runnable task) {
      tasks.add(task); // deferred: never executed on the forge thread
    }
  }

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  /** A fresh loop over an empty ChainDB at {@code dir}, deterministic pool keys (Conway 10). */
  private static ForgeLoop freshLoop(Path dir) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    return new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, 10, 0);
  }

  /**
   * (1) With logging ON, the 🎲 decision log is handed to the {@link ForgeTelemetrySink} rather
   * than written inline. A NON-leader slot returns at the leadership check (no forge log follows),
   * so the ONLY telemetry submission that slot is the decision log — exactly one task reaches the
   * drain.
   */
  @Test
  void decisionLogIsRoutedThroughTheTelemetrySink(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir);
    RecordingSink sink = new RecordingSink();
    loop.setTelemetrySink(sink);
    loop.setLogDecisions(true);

    // σ = 0 ⇒ never leads (p = 1 - (1-f)^0 = 0): forgeSlot returns at the leadership check.
    Optional<ForgeLoop.Forged> forged =
        loop.forgeSlot(100, bytes(4, 32), Ratio.ZERO, Ratio.of(1, 1), () -> List.<RawTx>of());

    assertTrue(forged.isEmpty(), "a zero-stake pool does not forge");
    assertEquals(
        1,
        sink.tasks.size(),
        "the decision log must be submitted to the async drain, not written inline on the forge"
            + " thread");
  }

  /** (1b) With logging OFF, nothing is emitted for a non-leader slot — no drain task at all. */
  @Test
  void noDecisionLogSubmittedWhenLoggingDisabled(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir);
    RecordingSink sink = new RecordingSink();
    loop.setTelemetrySink(sink);
    loop.setLogDecisions(false); // the fleet default

    loop.forgeSlot(100, bytes(4, 32), Ratio.ZERO, Ratio.of(1, 1), () -> List.<RawTx>of());

    assertEquals(0, sink.tasks.size(), "no decision log is emitted when logging is disabled");
  }

  /**
   * (2) The vrf-stage timing EXCLUDES the decision-log cost. On a leader slot with logging on, a
   * recording sink captures BOTH deferred tasks (the 🎲 decision log and the ⚒️ forge log) without
   * running them — yet {@link ForgeLoop.StageTiming#vrfNanos()} still holds a real measurement. So
   * the vrf stage was finalized with the decision log's sigmaStr/leaderFraction/printf provably
   * OUTSIDE its window: had the log been inline (the #164 bug), its synchronized printf would have
   * executed during {@code forgeSlot} regardless of the sink, and could not have been deferred.
   */
  @Test
  void vrfStageTimingExcludesTheDeferredDecisionLog(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir);
    RecordingSink sink = new RecordingSink();
    loop.setTelemetrySink(sink);
    loop.setLogDecisions(true);

    Ratio one = Ratio.of(1, 1); // σ = f = 1 ⇒ always leads
    ForgeLoop.Forged b =
        loop.forgeSlot(100, bytes(4, 32), one, one, () -> List.<RawTx>of()).orElseThrow();
    assertTrue(b.slot() == 100, "the leader slot forged");

    ForgeLoop.StageTiming st = loop.lastStageTiming();
    assertTrue(st.vrfNanos() > 0, "a real vrf-stage timing was captured for the forged block");
    assertEquals(
        2,
        sink.tasks.size(),
        "both the 🎲 decision log and the ⚒️ forge log were deferred to the drain (neither ran on"
            + " the forge thread, so neither is inside the vrf window)");

    // The deferred tasks still work when the drain runs them (they just do so off the forge path).
    sink.tasks.forEach(Runnable::run);
  }
}
