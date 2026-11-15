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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongFunction;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * NDC-B22, never fail open (owner decision 2026-10-19), at the production body supplier: a
 * ledger-epoch source that is wired but reports no epoch ({@code -1}, the tracker never seeded)
 * while the forging slot's epoch is known, or a wired slot-to-epoch map with no epoch for the slot,
 * yields an EMPTY body, empties the captured EB overflow (no EB is announced), counts it and logs
 * one WARNING per supplier. With no source wired at all (a unit fixture; a production producer
 * cannot be, see {@code Regression_b22_every_boot_arm_wires_the_forge_epoch}) the supplier packs as
 * before. The same relation at the ForgeRetention belt is pinned in ledger-conway by {@code
 * Regression_b22_unknown_epoch_fails_closed}.
 */
final class Regression_b22_unknown_epoch_fails_closed_at_the_supplier {

  private static final long EPOCH_LENGTH = 100L;
  private static final long STATE_EPOCH = 4L;
  private static final long BOUNDARY = (STATE_EPOCH + 1) * EPOCH_LENGTH;
  private static final ProtocolParams PARAMS = new ProtocolParams(0, 0);
  private static final BlockPacker.Limits UNLIMITED = new BlockPacker.Limits(1 << 20, 0, 0);
  private static final long[] SLOTS = {0L, STATE_EPOCH * EPOCH_LENGTH + 1, BOUNDARY, BOUNDARY + 7};

  private static final byte[] A = tx(filled(32, 0x01));
  private static final byte[] B = tx(filled(32, 0x02));

  /** What one supplier call logged, split the way the node's console logger routes it. */
  private record Logged(String out, String err) {}

  private static Logged logged(Runnable action) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream savedOut = System.out;
    PrintStream savedErr = System.err;
    try {
      System.setOut(new PrintStream(out, true));
      System.setErr(new PrintStream(err, true));
      action.run();
    } finally {
      System.setOut(savedOut);
      System.setErr(savedErr);
    }
    return new Logged(out.toString(), err.toString());
  }

  /**
   * (-) A wired source reporting -1 at ANY slot: an empty body, the EB overflow emptied (a sentinel
   * is planted first, so this has teeth), the mempool untouched, the unknown counter and not the
   * boundary one.
   */
  @Test
  void aWiredSourceReportingMinusOneYieldsAnEmptyBodyAndNoEb() {
    Mempool mempool = held(new AtomicLong(-1L), epochMap());
    List<Mempool.Tx> sentinel = mempool.forgeSnapshot();
    assertEquals(2, sentinel.size(), "fixture: both held");
    AtomicReference<List<Mempool.Tx>> overflow = new AtomicReference<>(sentinel);
    LongFunction<List<RawTx>> supplier = supplier(mempool, UNLIMITED, overflow);

    long counted = 0;
    for (long slot : SLOTS) {
      overflow.set(sentinel);
      List<RawTx> body = supplier.apply(slot);
      assertTrue(body.isEmpty(), "nothing is signed at slot " + slot);
      assertTrue(overflow.get().isEmpty(), "no EB is announced at slot " + slot);
      assertEquals(++counted, mempool.registrationRefusals().epochUnknownEmptyBodies());
    }
    assertEquals(0L, mempool.registrationRefusals().boundaryEmptyBodies());
    assertEquals(2, mempool.size(), "a forge-time decision: nothing is dropped");
  }

  /** (-) The WARNING is logged once per supplier; the counter keeps counting. */
  @Test
  void theWarningIsLoggedOncePerSupplier() {
    Mempool mempool = held(new AtomicLong(-1L), epochMap());
    LongFunction<List<RawTx>> supplier = supplier(mempool, UNLIMITED, new AtomicReference<>());

    Logged first = logged(() -> supplier.apply(BOUNDARY));
    Logged second = logged(() -> supplier.apply(BOUNDARY + 1));

    assertTrue(first.err().contains("NDC-B22 fail closed"), first.err());
    assertTrue(first.err().contains("ledger epoch UNKNOWN"), first.err());
    assertTrue(first.err().contains("EMPTY body"), first.err());
    assertFalse(second.err().contains("NDC-B22 fail closed"), second.err());
    assertEquals(2L, mempool.registrationRefusals().epochUnknownEmptyBodies());

    // Another supplier (another pool) warns again.
    Logged other =
        logged(() -> supplier(mempool, UNLIMITED, new AtomicReference<>()).apply(BOUNDARY));
    assertTrue(other.err().contains("NDC-B22 fail closed"), other.err());
  }

  /** (+) No source wired: the supplier packs at every slot, as before, and counts nothing. */
  @Test
  void noSourcePacksUnchanged() {
    Mempool mempool = held(null, epochMap());
    LongFunction<List<RawTx>> supplier = supplier(mempool, UNLIMITED, new AtomicReference<>());

    for (long slot : SLOTS) {
      assertEquals(2, supplier.apply(slot).size(), "packs at slot " + slot);
    }
    assertEquals(0L, mempool.registrationRefusals().epochUnknownEmptyBodies());
    assertEquals(0L, mempool.registrationRefusals().boundaryEmptyBodies());
  }

  /** (+/-) Once the tracker is seeded the supplier packs; a later unseeded reading closes again. */
  @Test
  void seedingOpensAndUnseedingClosesAgain() {
    AtomicLong ledgerEpoch = new AtomicLong(-1L);
    Mempool mempool = held(ledgerEpoch, epochMap());
    LongFunction<List<RawTx>> supplier = supplier(mempool, UNLIMITED, new AtomicReference<>());
    long sameEpochSlot = STATE_EPOCH * EPOCH_LENGTH + 1;

    assertTrue(supplier.apply(sameEpochSlot).isEmpty(), "unseeded: closed");
    ledgerEpoch.set(STATE_EPOCH);
    assertEquals(2, supplier.apply(sameEpochSlot).size(), "seeded: packs");
    ledgerEpoch.set(-1L);
    assertTrue(supplier.apply(sameEpochSlot).isEmpty(), "unseeded again: closed");
  }

  /** (-) A wired map that has no epoch for the slot: empty body, with or without a source. */
  @Test
  void aWiredMapWithoutAnEpochYieldsAnEmptyBody() {
    for (AtomicLong source : new AtomicLong[] {new AtomicLong(STATE_EPOCH), null}) {
      Mempool mempool = held(source, slot -> -1L);
      AtomicReference<List<Mempool.Tx>> overflow =
          new AtomicReference<>(mempool.forgeSnapshot());

      List<RawTx> body = supplier(mempool, UNLIMITED, overflow).apply(BOUNDARY);

      assertTrue(body.isEmpty());
      assertTrue(overflow.get().isEmpty());
      assertEquals(1L, mempool.registrationRefusals().epochUnknownEmptyBodies());
    }
  }

  // ── harness ───────────────────────────────────────────────────────────────────────────────────

  private static LongUnaryOperator epochMap() {
    return slot -> slot / EPOCH_LENGTH;
  }

  private static RawTx oneRaw(Mempool mempool) {
    return mempool.forgeSnapshot().get(0).toRawTx().orElseThrow();
  }

  private static LongFunction<List<RawTx>> supplier(
      Mempool mempool,
      BlockPacker.Limits limits,
      AtomicReference<List<Mempool.Tx>> capturedEbOverflow) {
    return ProducerWiring.productionForgeBodySupplier(
        mempool,
        new AtomicBoolean(),
        () -> limits,
        () -> 10,
        null,
        null,
        capturedEbOverflow,
        new AtomicReference<>(ForgeTelemetrySink.DIRECT),
        null,
        null,
        null);
  }

  /** Both transfers admitted; the ledger-epoch source is {@code ledgerEpoch}, unwired if null. */
  private static Mempool held(AtomicLong ledgerEpoch, LongUnaryOperator epochOfSlot) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] raw : List.of(A, B)) {
      for (Transaction.Input in : Mempool.Tx.decode(raw).transaction().readInputs()) {
        tip.put(in, UtxoEntry.ofCoin(5_000));
      }
    }
    Mempool mempool = new Mempool(tip, PARAMS, -1, 1 << 20);
    mempool.setProtocolMajor(10);
    mempool.setEpochOfSlot(epochOfSlot);
    if (ledgerEpoch != null) {
      mempool.setLedgerEpochSource(ledgerEpoch::get);
    }
    for (byte[] raw : List.of(A, B)) {
      Mempool.Result admitted = mempool.admit(raw);
      assertTrue(admitted instanceof Mempool.Accepted, "fixture: admitted: " + admitted);
    }
    return mempool;
  }

  /** One input, one 5000-lovelace output, no fee, no declaration. */
  private static byte[] tx(byte[] inputId) {
    CborWriter body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(5_000)
            .writeUInt(2)
            .writeUInt(0);
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body.toByteArray())
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }
}
