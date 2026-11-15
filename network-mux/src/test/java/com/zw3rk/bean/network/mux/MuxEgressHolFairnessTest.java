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
package com.zw3rk.bean.network.mux;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Test A (Track A.2 — lode/research/performance/follow-stall-under-diffusion-load.md §5/§6): egress
 * head-of-line fairness. {@link EgressScheduler} (#21) already admits a ready HIGH writer ahead of
 * any <em>waiting</em> LOW writer ({@link MuxEgressPriorityTest}), but its documented residual is
 * <b>message-granular</b> preemption: an already-in-flight LOW message runs to completion before
 * the next holder is chosen (see the {@code EgressScheduler} class doc), so one oversized LOW write
 * — a large TxSubmission2 {@code ReplyTxs} — can still delay a ready HIGH write (ChainSync {@code
 * RequestNext}/{@code RequestRange}) by that whole message's write duration.
 *
 * <p>This drives the real {@link Mux#writeSdu}/{@link EgressScheduler} path over a throttled {@link
 * MuxBearer} test double (a real socket write takes real wall-clock time proportional to bytes
 * written; the double makes that duration deterministic and short) and asserts HIGH's admission
 * latency is bounded to about one SDU chunk's write, never the whole oversized LOW message's.
 */
final class MuxEgressHolFairnessTest {

  /** Chunks (each {@link Mux#MAX_SDU_PAYLOAD} bytes) making up the oversized LOW message. */
  private static final int LOW_CHUNKS = 8;

  /** Simulated duration of one physical bearer write (one SDU chunk). */
  private static final long CHUNK_WRITE_MILLIS = 100;

  /**
   * HIGH admission-latency bound: generous enough to absorb scheduling jitter around ONE chunk
   * write, but far below the full {@code LOW_CHUNKS * CHUNK_WRITE_MILLIS} a message-granular
   * scheduler would impose — the RED/GREEN discriminator.
   */
  private static final long HIGH_ADMIT_BOUND_MILLIS = 3 * CHUNK_WRITE_MILLIS;

  /**
   * A {@link MuxBearer} whose {@link #writeFully} simulates a slow physical write: it blocks for a
   * fixed duration and records the protocol id + payload + wall-clock timestamp of every call, so
   * the test can measure how long a competing writer waited for its first SDU to reach the wire —
   * without any sleep in the assertion path itself (assertions compare recorded {@code nanoTime}s).
   */
  private static final class ThrottledBearer implements MuxBearer {
    record TimedWrite(int protocolId, byte[] payload, long atNanos) {}

    final List<TimedWrite> writes = Collections.synchronizedList(new ArrayList<>());
    private final long delayNanos;

    ThrottledBearer(long delayMillis) {
      this.delayNanos = TimeUnit.MILLISECONDS.toNanos(delayMillis);
    }

    @Override
    public void readFully(byte[] dst, int off, int len) {
      throw new MuxException("unexpected read in egress-only test");
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {
      SduHeader header = SduHeader.decode(src, off);
      byte[] payload = new byte[header.length()];
      System.arraycopy(src, off + SduHeader.SIZE, payload, 0, header.length());
      writes.add(new TimedWrite(header.protocolId(), payload, System.nanoTime()));
      LockSupport.parkNanos(delayNanos); // simulate the slow physical write
    }

    @Override
    public void close() {}
  }

  private static void awaitUntil(String what, BooleanSupplier cond) {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("timed out waiting for: " + what);
      }
      LockSupport.parkNanos(100_000); // 0.1 ms, CPU-friendly
    }
  }

  @Test
  @Timeout(40)
  void highRequestNextIsNotDelayedByAnOversizedInFlightLowMessage() throws InterruptedException {
    // HC59: the bound holds under both egress schedulings (round-robin: HIGH's turn comes after
    // the in-flight LOW chunk; priority: HIGH is admitted ahead of LOW's next chunk).
    for (EgressScheduling mode : EgressScheduling.values()) {
      highIsAdmittedWithinAboutOneChunk(mode);
    }
  }

  private void highIsAdmittedWithinAboutOneChunk(EgressScheduling mode)
      throws InterruptedException {
    ThrottledBearer bearer = new ThrottledBearer(CHUNK_WRITE_MILLIS);
    Mux mux = new Mux(bearer).egressScheduling(mode); // ingress not started: drive writeSdu
    EgressScheduler sched = mux.egressSchedulerForTest();

    // One oversized LOW (TxSubmission2) message: exactly LOW_CHUNKS * MAX_SDU_PAYLOAD bytes, so it
    // splits into exactly LOW_CHUNKS physical writes. Filled with a recognizable pattern so the
    // reassembly check below can catch any framing corruption the fix might introduce.
    byte[] oversizedLow = new byte[LOW_CHUNKS * Mux.MAX_SDU_PAYLOAD];
    for (int i = 0; i < oversizedLow.length; i++) {
      oversizedLow[i] = (byte) i;
    }

    Thread lowWriter =
        new Thread(
            () ->
                mux.writeSdu(
                    MiniProtocolId.TX_SUBMISSION2.number(),
                    false,
                    oversizedLow,
                    0,
                    oversizedLow.length),
            "low-oversized-writer");
    lowWriter.start();
    // Confirm the LOW writer genuinely holds the bearer before racing the HIGH writer in —
    // otherwise HIGH could win the gate before LOW ever becomes "in flight".
    awaitUntil("the oversized LOW write to occupy the bearer", sched::busyForTest);

    byte[] requestNext = {0x00}; // stand-in for a small ChainSync RequestNext payload
    long t0 = System.nanoTime();
    Thread highWriter =
        new Thread(
            () ->
                mux.writeSdu(
                    MiniProtocolId.CHAIN_SYNC.number(), false, requestNext, 0, requestNext.length),
            "high-request-next");
    highWriter.start();

    lowWriter.join(TimeUnit.SECONDS.toMillis(15));
    highWriter.join(TimeUnit.SECONDS.toMillis(15));

    // The first physical write carrying the HIGH (ChainSync) protocol id: how long after HIGH
    // became ready did it actually reach the wire?
    ThrottledBearer.TimedWrite highWrite =
        bearer.writes.stream()
            .filter(w -> w.protocolId() == MiniProtocolId.CHAIN_SYNC.number())
            .findFirst()
            .orElseThrow(() -> new AssertionError("HIGH (ChainSync) SDU never reached the wire"));
    long highAdmitMillis = TimeUnit.NANOSECONDS.toMillis(highWrite.atNanos() - t0);

    assertTrue(
        highAdmitMillis < HIGH_ADMIT_BOUND_MILLIS,
        "HIGH RequestNext should be admitted within ~one LOW chunk's write ("
            + HIGH_ADMIT_BOUND_MILLIS
            + "ms), but waited "
            + highAdmitMillis
            + "ms behind the oversized LOW message ("
            + (LOW_CHUNKS * CHUNK_WRITE_MILLIS)
            + "ms total) — message-granular egress priority (EgressScheduler.java class doc) is"
            + " not bounding an oversized single message.");

    // Wire correctness: despite HIGH's SDU landing between LOW's chunks, LOW's own byte stream
    // (concatenating only its SDUs, in the order they were written) must still reassemble to the
    // exact original payload — interleaving other channels' SDUs must never reorder or corrupt a
    // channel's own bytes.
    byte[] reassembledLow = new byte[oversizedLow.length];
    int pos = 0;
    for (ThrottledBearer.TimedWrite w : bearer.writes) {
      if (w.protocolId() == MiniProtocolId.TX_SUBMISSION2.number()) {
        System.arraycopy(w.payload(), 0, reassembledLow, pos, w.payload().length);
        pos += w.payload().length;
      }
    }
    assertTrue(pos == oversizedLow.length, "LOW message chunk bytes missing after interleaving");
    assertArrayEquals(
        oversizedLow,
        reassembledLow,
        "LOW message bytes must reassemble intact despite HIGH interleaving");

    mux.close();
  }
}
