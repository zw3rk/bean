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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.perf.LiveMetrics;
import com.zw3rk.bean.node.perf.MetricsServer;
import com.zw3rk.bean.storage.ChainDb;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * T2: the async MONITOR worker is a diagnostic, so a bug in it must not cost leader slots. An
 * {@link Error} that is not a fatal JVM fault (StackOverflowError, AssertionError) disables the
 * monitor (counted, one ERROR, gauge {@code bean_multipeer_gate_monitor_disabled 1}) and the node
 * carries on; an {@link OutOfMemoryError} still halts the node (exit 70). Precedent: {@code
 * RatifyEnactShadow} (E46 L1). Supersedes the WS78 "any Error on the MONITOR worker halts" case.
 */
final class Regression_t2_monitor_worker_error_disables_monitor {

  private final List<Integer> halts = new CopyOnWriteArrayList<>();
  private NodeFatal.Halter previous;

  @BeforeEach
  void armRecordingHalter() {
    previous = NodeFatal.arm(halts::add);
  }

  @AfterEach
  void restoreHalter() {
    NodeFatal.arm(previous);
  }

  @Test
  @Timeout(30)
  void aStackOverflowOnTheWorkerDisablesTheMonitorAndTheNodeCarriesOn() throws Exception {
    assertDisabledNotHalted(new StackOverflowError("injected on the MONITOR worker"));
  }

  @Test
  @Timeout(30)
  void anAssertionErrorOnTheWorkerDisablesTheMonitorAndTheNodeCarriesOn() throws Exception {
    assertDisabledNotHalted(new AssertionError("injected on the MONITOR worker"));
  }

  @Test
  @Timeout(30)
  void anOutOfMemoryErrorOnTheWorkerStillHaltsTheNode() throws Exception {
    BlockValidator validator = poisoned(new OutOfMemoryError("injected on the MONITOR worker"));
    MultiPeerBranchLedgerGate gate = newGate(validator);
    try {
      gate.enqueueMonitor(capture(gate));
      await(() -> !halts.isEmpty(), "the OutOfMemoryError reaches NodeFatal");
      assertEquals(NodeFatal.EXIT_CODE, halts.get(0));
      assertEquals(1, gate.monitorWorkerFaults(), "counted before the halt");
      assertFalse(gate.monitorDisabled(), "a fatal fault is the node's to handle");
    } finally {
      gate.close();
    }
  }

  private void assertDisabledNotHalted(Error injected) throws Exception {
    MultiPeerBranchLedgerGate gate = newGate(poisoned(injected));
    try {
      gate.enqueueMonitor(capture(gate));
      await(gate::monitorDisabled, "the worker disables the monitor");
      assertEquals(1, gate.monitorWorkerFaults(), "the Error is counted");
      assertEquals(List.of(), halts, "the node is not halted");
      assertNull(capture(gate), "a disabled monitor captures nothing more");
      String text = MetricsServer.renderPrometheus(new LiveMetrics(16).snapshot());
      assertTrue(text.contains("bean_multipeer_gate_monitor_disabled"), "family present: " + text);
      assertTrue(
          MetricsServer.GateGauges.of(gate).monitorDisabled() == 1, "the gauge reads 1 once off");
    } finally {
      gate.close();
    }
  }

  private static BlockValidator poisoned(Error injected) {
    BlockValidator validator = new BlockValidator(new HashMap<>(), null, -1);
    // The worker reads the job's staleness supplier before each block (WS57 L2a).
    validator.setParentPinClock(
        p ->
            () -> {
              throw injected;
            });
    return validator;
  }

  private static MultiPeerBranchLedgerGate newGate(BlockValidator validator) {
    return MultiPeerBranchLedgerGate.configure(
        validator, MultiPeerBranchLedgerGate.Mode.MONITOR, false);
  }

  private static Object capture(MultiPeerBranchLedgerGate gate) {
    byte[] raw = conwayBlock(bare(7, 700, new byte[32]));
    byte[] hash = new byte[32];
    hash[31] = 7;
    ReorgCoordinator.ForkBlock block =
        new ReorgCoordinator.ForkBlock(
            new ChainDb.Block(7, 700, hash, new byte[32], new byte[0], raw),
            new LedgerPoint(700, hash),
            raw);
    return gate.captureForMonitor(new LedgerPoint(600, new byte[32]), true, List.of(block));
  }

  private static void await(BooleanSupplier cond, String what) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("not within 10 s: " + what);
      }
      Thread.sleep(10);
    }
  }

  // ---- fixtures (as Regression_ws78_thread_error_policy) -----------------------------------------

  private static final byte[] ISSUER = filled(32, 0xA0);
  private static final List<byte[]> EMPTY_BODY_SEGMENTS =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  private static byte[] bare(long blockNo, long slot, byte[] prevHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeEncoded(new CborWriter().writeBytes(prevHash).toByteArray())
        .writeBytes(ISSUER)
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x40))
        .writeBytes(filled(80, 0x44))
        .writeUInt(1)
        .writeBytes(bodyHashOf(EMPTY_BODY_SEGMENTS))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  private static byte[] conwayBlock(byte[] bareHeader) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(bareHeader)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }
}
