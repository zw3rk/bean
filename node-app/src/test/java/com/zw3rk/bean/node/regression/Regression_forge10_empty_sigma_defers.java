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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.LeadershipScheduleEmitter.Result;
import com.zw3rk.bean.node.LeadershipScheduleEmitter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for FORGE-10 (2026-07-13 deep review): {@link LeadershipScheduleEmitter} could print a
 * false {@code "σ=0 → 0 leader slots"} — and emit an empty schedule — when the stake distribution
 * was merely <em>unavailable</em>, not genuinely zero.
 *
 * <p><b>The defect.</b> The {@link PoolDistributionSource} contract is explicit: {@code
 * Optional.empty()} means "I cannot derive leadership for this epoch yet", NEVER "no pools". The
 * emitter's {@code sigmaFor} helper coalesced that empty to {@link Ratio#ZERO} (an {@code orElse}),
 * so a transient miss made every pool print {@code σ=0 → 0 leader slots} and the emitter wrote an
 * empty {@code .ics}. The {@code 📅} log is the team's designated schedule source of truth (two
 * mispredictions already), so a false whole-epoch skip is a real mis-signal. The producer's
 * provider ({@code LeadershipScheduleProvider.attemptBuild}) already gets this right — it DEFERs on
 * a null σ ("never bake a transient σ=0 miss into a whole-epoch skip").
 *
 * <p><b>The fix.</b> Mirror the provider: when there are pools to schedule but the distribution is
 * unavailable, withhold ({@link Result#WITHHELD_SIGMA_UNAVAILABLE}) — compute nothing, write
 * nothing. A pool ABSENT from an <em>available</em> distribution is still a genuine σ=0 (no active
 * stake), reported as before.
 *
 * <p><b>The pin.</b> With a real staked pool key dir and an <em>unavailable</em> distribution, the
 * emitter defers and writes no file; pre-fix it coalesced σ to 0 and returned {@code EMITTED} with
 * an empty calendar (the false σ=0). With an <em>available</em> distribution the emitter proceeds
 * (here the pool is absent from it → a genuine σ=0 → an emitted, empty calendar) — the available
 * case is never withheld.
 *
 * <p>No native VRF is exercised: a σ=0 pool skips the per-slot VRF sweep, so the test needs only
 * pure-Java KES/Blake2b key material.
 */
final class Regression_forge10_empty_sigma_defers {

  private static final Instant PREVIEW_START = Instant.parse("2022-10-25T00:00:00Z");
  private static final long STAB = 80L * 432; // Preview randomness-stabilisation window (34560)
  private static final Ratio F = Ratio.of(1, 20);

  @Test
  void unavailableDistributionDefersInsteadOfPrintingFalseSigmaZero(@TempDir Path tmp)
      throws Exception {
    EpochSchedule preview = EpochSchedule.forNetwork("preview");
    long epoch = 1337;
    long firstSlot = preview.firstSlotOf(epoch);
    long liveSlot = firstSlot - STAB; // η frozen (passes the stability gate → reaches the σ gate)
    Path pool = writePoolKeyDir(tmp.resolve("pool-a"), (byte) 0x11);
    Path out = tmp.resolve("leadership-1337.ics");

    // (a) DEFER: an unavailable distribution (Optional.empty) with a real pool to schedule must
    // withhold — compute nothing, write nothing. Pre-fix: σ coalesced to 0 → EMITTED + a file
    // written with a false "σ=0 → 0 leader slots", so this assertion fails.
    PoolDistributionSource unavailable = e -> Optional.empty();
    Result deferred =
        LeadershipScheduleEmitter.emit(
            out,
            epoch,
            new byte[32],
            List.of(pool),
            unavailable,
            preview,
            PREVIEW_START,
            F,
            liveSlot,
            STAB);
    assertEquals(
        Result.WITHHELD_SIGMA_UNAVAILABLE,
        deferred,
        "an unavailable stake distribution defers, never a false σ=0");
    assertFalse(Files.exists(out), "no schedule file is written when σ is unavailable");

    // (b) AVAILABLE: a present distribution is never withheld. Here it does not contain our pool,
    // so
    // σ=0 is GENUINE (no active stake) — the emitter proceeds and writes an (empty) calendar.
    PoolDistribution someOtherPool =
        new PoolDistribution(
            List.of(
                new PoolDistribution.PoolStake(new byte[28], new byte[32], 1L, 10L, 1_000_000L)),
            10L);
    PoolDistributionSource available = e -> Optional.of(someOtherPool);
    Result emitted =
        LeadershipScheduleEmitter.emit(
            out,
            epoch,
            new byte[32],
            List.of(pool),
            available,
            preview,
            PREVIEW_START,
            F,
            liveSlot,
            STAB);
    assertEquals(
        Result.EMITTED, emitted, "an available distribution is not withheld (genuine σ=0 emits)");
    assertTrue(Files.exists(out), "the schedule file is written once σ is available");
  }

  // ── minimal cardano-cli-format pool key dir (pure Java: KES via Sum6Kes.genKey, no native VRF)
  // ──

  /** Write the five TextEnvelope files {@code PoolKeys.loadFrom} needs; returns {@code dir}. */
  private static Path writePoolKeyDir(Path dir, byte seed) throws Exception {
    Files.createDirectories(dir);
    byte[] kesSeed = new byte[Sum6Kes.SEED_SIZE];
    kesSeed[0] = seed;
    byte[] kesSk = Sum6Kes.serialize(Sum6Kes.genKey(kesSeed));
    writeEnvelope(dir.resolve("kes.skey"), byteStringCbor(kesSk));
    writeEnvelope(dir.resolve("vrf.skey"), byteStringCbor(new byte[64])); // unused for a σ=0 pool
    writeEnvelope(dir.resolve("vrf.vkey"), byteStringCbor(new byte[32]));
    writeEnvelope(dir.resolve("cold.vkey"), byteStringCbor(coldVkey(seed)));
    // opcert.cert = [[hot_kes_vkey, counter, kes_period, cold_signature], cold_vkey]; only the
    // inner
    // four fields are read back — the values are never used by emit(), so placeholders suffice.
    byte[] opcert =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(4)
            .writeBytes(new byte[32]) // hot_kes_vkey
            .writeUInt(0) // counter
            .writeUInt(0) // kes_period
            .writeBytes(new byte[64]) // cold_signature
            .writeBytes(coldVkey(seed)) // cold_vkey
            .toByteArray();
    writeEnvelope(dir.resolve("opcert.cert"), opcert);
    return dir;
  }

  private static byte[] coldVkey(byte seed) {
    byte[] v = new byte[32];
    v[0] = seed;
    v[1] = (byte) 0xC0;
    return v;
  }

  private static byte[] byteStringCbor(byte[] raw) {
    return new CborWriter().writeBytes(raw).toByteArray();
  }

  private static void writeEnvelope(Path file, byte[] cbor) throws Exception {
    Files.writeString(file, "{\"cborHex\":\"" + HexFormat.of().formatHex(cbor) + "\"}");
  }
}
