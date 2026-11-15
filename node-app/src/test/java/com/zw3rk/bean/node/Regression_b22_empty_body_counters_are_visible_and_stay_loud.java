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
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.node.perf.MetricsSections;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;

/**
 * NDC-B22 operator surface: the empty-body counters are on the forge tick line and on {@code
 * /metrics}, and the WARNING stays loud while the state persists (a stalled ledger fold): a
 * boundary empty body repeats the WARNING on every consecutive one for the same ledger epoch, an
 * epoch-unknown one logs the first and every 10th of a consecutive run.
 */
final class Regression_b22_empty_body_counters_are_visible_and_stay_loud {

  private static final long EPOCH_LENGTH = 100L;
  private static final long STATE_EPOCH = 4L;
  private static final long BOUNDARY = (STATE_EPOCH + 1) * EPOCH_LENGTH;
  private static final ProtocolParams PARAMS = new ProtocolParams(0, 0);
  private static final BlockPacker.Limits UNLIMITED = new BlockPacker.Limits(1 << 20, 0, 0);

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

  private static int occurrences(String text, String needle) {
    int n = 0;
    for (int i = text.indexOf(needle); i >= 0; i = text.indexOf(needle, i + 1)) {
      n++;
    }
    return n;
  }

  // -- (1) the forge tick line ------------------------------------------------------------------

  /** (+) A boundary empty body: the forge tick line carries both counters, the new one at 1. */
  @Test
  void theForgeTickLinePrintsTheBoundaryCounter() {
    Mempool mempool = held(new AtomicLong(STATE_EPOCH));
    LongFunction<List<RawTx>> supplier = supplier(mempool);

    Logged log = logged(() -> supplier.apply(BOUNDARY));

    assertTrue(log.out().contains("forge tick"), log.out());
    assertTrue(
        log.out().contains("boundaryEmpty=1 epochUnknownEmpty=0"),
        "the tick line prints both counters: " + log.out());
  }

  /** (+) An epoch-unknown empty body: the forge tick line carries the unknown counter at 1. */
  @Test
  void theForgeTickLinePrintsTheEpochUnknownCounter() {
    Mempool mempool = held(new AtomicLong(-1L));
    LongFunction<List<RawTx>> supplier = supplier(mempool);

    Logged log = logged(() -> supplier.apply(BOUNDARY));

    assertTrue(
        log.out().contains("boundaryEmpty=0 epochUnknownEmpty=1"),
        "the tick line prints both counters: " + log.out());
  }

  /** (-) A tick that packs prints both counters at their zero, not nothing. */
  @Test
  void aPackingTickPrintsBothCountersAtZero() {
    Mempool mempool = held(new AtomicLong(STATE_EPOCH));
    LongFunction<List<RawTx>> supplier = supplier(mempool);

    long slot = STATE_EPOCH * EPOCH_LENGTH + 1;
    Logged log = logged(() -> assertEquals(2, supplier.apply(slot).size()));

    assertTrue(log.out().contains("packed=2"), log.out());
    assertTrue(log.out().contains("boundaryEmpty=0 epochUnknownEmpty=0"), log.out());
  }

  // -- (2) the WARNING stays loud ---------------------------------------------------------------

  /** (+) Epoch unknown: WARNING at the 1st, 10th and 20th of 25 consecutive, and only those. */
  @Test
  void theEpochUnknownWarningRepeatsEveryTenthConsecutiveEmptyBody() {
    Mempool mempool = held(new AtomicLong(-1L));
    LongFunction<List<RawTx>> supplier = supplier(mempool);

    Logged all =
        logged(
            () -> {
              for (int i = 0; i < 25; i++) {
                assertTrue(supplier.apply(BOUNDARY + i).isEmpty());
              }
            });

    assertEquals(3, occurrences(all.err(), "NDC-B22 fail closed"), all.err());
    assertTrue(all.err().contains("consecutive=1;"), all.err());
    assertTrue(all.err().contains("consecutive=10;"), all.err());
    assertTrue(all.err().contains("consecutive=20;"), all.err());
    assertFalse(all.err().contains("consecutive=2;"), all.err());
    assertTrue(all.err().contains(ForgeEmptyBodyStatus.LOG_TAG), all.err());
    assertEquals(25L, mempool.registrationRefusals().epochUnknownEmptyBodies());
  }

  /** (-) A packed body ends the run: the next epoch-unknown empty body warns as a first again. */
  @Test
  void aPackedBodyEndsTheEpochUnknownRun() {
    AtomicLong ledgerEpoch = new AtomicLong(-1L);
    Mempool mempool = held(ledgerEpoch);
    LongFunction<List<RawTx>> supplier = supplier(mempool);
    long sameEpochSlot = STATE_EPOCH * EPOCH_LENGTH + 1;

    Logged first = logged(() -> supplier.apply(sameEpochSlot));
    Logged second = logged(() -> supplier.apply(sameEpochSlot));
    assertTrue(first.err().contains("consecutive=1;"), first.err());
    assertFalse(second.err().contains("NDC-B22 fail closed"), second.err());

    ledgerEpoch.set(STATE_EPOCH);
    assertEquals(2, supplier.apply(sameEpochSlot).size(), "seeded: packs, ends the run");
    ledgerEpoch.set(-1L);

    Logged again = logged(() -> supplier.apply(sameEpochSlot));
    assertTrue(
        again.err().contains("consecutive=1;"), "a new run warns as its first: " + again.err());
  }

  /** (+) Boundary: every consecutive empty body after the first stays a WARNING. */
  @Test
  void everyConsecutiveBoundaryEmptyBodyAfterTheFirstIsAWarning() {
    Mempool mempool = held(new AtomicLong(STATE_EPOCH));
    LongFunction<List<RawTx>> supplier = supplier(mempool);

    Logged first = logged(() -> supplier.apply(BOUNDARY));
    assertFalse(first.err().contains("SECOND consecutive"), first.err());
    for (int i = 1; i <= 5; i++) {
      long slot = BOUNDARY + 10L * i;
      Logged repeat = logged(() -> supplier.apply(slot));
      assertTrue(
          repeat.err().contains("SECOND consecutive"), "slot " + slot + ": " + repeat.err());
      assertTrue(repeat.err().contains(ForgeEmptyBodyStatus.LOG_TAG), repeat.err());
    }
    assertEquals(6L, mempool.registrationRefusals().boundaryEmptyBodies());
  }

  /** (-) An epoch-unknown empty body between two boundary ones means the second is not a repeat. */
  @Test
  void anEpochUnknownBodyBetweenTwoBoundaryBodiesBreaksTheRepeat() {
    AtomicLong ledgerEpoch = new AtomicLong(STATE_EPOCH);
    Mempool mempool = held(ledgerEpoch);
    LongFunction<List<RawTx>> supplier = supplier(mempool);

    supplier.apply(BOUNDARY); // boundary empty
    ledgerEpoch.set(-1L);
    supplier.apply(BOUNDARY + 1); // epoch unknown empty
    ledgerEpoch.set(STATE_EPOCH);
    Logged log = logged(() -> supplier.apply(BOUNDARY + 2));

    assertFalse(log.err().contains("SECOND consecutive"), log.err());
  }

  /** The cadence: the first, then every 10th, never 0 or a negative count. */
  @Test
  void theWarningCadenceIsFirstThenEveryTenth() {
    assertFalse(ForgeEmptyBodyStatus.warnEpochUnknown(0));
    assertFalse(ForgeEmptyBodyStatus.warnEpochUnknown(-10));
    assertTrue(ForgeEmptyBodyStatus.warnEpochUnknown(1));
    for (long n = 2; n < 10; n++) {
      assertFalse(ForgeEmptyBodyStatus.warnEpochUnknown(n), "n=" + n);
    }
    assertTrue(ForgeEmptyBodyStatus.warnEpochUnknown(10));
    assertFalse(ForgeEmptyBodyStatus.warnEpochUnknown(11));
    assertTrue(ForgeEmptyBodyStatus.warnEpochUnknown(100));
  }

  // -- (3) /metrics -----------------------------------------------------------------------------

  /** (+) Both counters are on the section text, with their current values. */
  @Test
  void bothCountersAreOnTheMetricsSection() {
    Mempool mempool = held(new AtomicLong(STATE_EPOCH));
    LongFunction<List<RawTx>> supplier = supplier(mempool);
    MetricsSections sections = new MetricsSections();
    try (MetricsSections.Registration reg = ForgeEmptyBodyStatus.register(sections, mempool)) {
      String before = sections.render();
      assertTrue(before.contains("bean_forge_empty_body_boundary_total 0\n"), before);
      assertTrue(before.contains("bean_forge_empty_body_epoch_unknown_total 0\n"), before);
      assertTrue(before.contains("# TYPE bean_forge_empty_body_boundary_total counter"), before);

      logged(() -> supplier.apply(BOUNDARY));
      logged(() -> supplier.apply(BOUNDARY + 1));

      String after = sections.render();
      assertTrue(after.contains("bean_forge_empty_body_boundary_total 2\n"), after);
      assertTrue(after.contains("bean_forge_empty_body_epoch_unknown_total 0\n"), after);
    }
    assertEquals("", sections.render(), "closing the registration removes the section");
  }

  /** (-) No mempool registers nothing; the metric names are the added, fixed contract. */
  @Test
  void noMempoolRegistersNothingAndTheNamesAreFixed() {
    MetricsSections sections = new MetricsSections();
    assertNull(ForgeEmptyBodyStatus.register(sections, null));
    assertEquals("", sections.render());
    assertEquals("bean_forge_empty_body_boundary_total", ForgeEmptyBodyStatus.BOUNDARY_METRIC);
    assertEquals(
        "bean_forge_empty_body_epoch_unknown_total", ForgeEmptyBodyStatus.EPOCH_UNKNOWN_METRIC);
    assertEquals("", ForgeEmptyBodyStatus.statusFragment(null));
  }

  // -- harness ----------------------------------------------------------------------------------

  private static LongFunction<List<RawTx>> supplier(Mempool mempool) {
    return ProducerWiring.productionForgeBodySupplier(
        mempool,
        new AtomicBoolean(),
        () -> UNLIMITED,
        () -> 10,
        null,
        null,
        new AtomicReference<>(),
        new AtomicReference<>(ForgeTelemetrySink.DIRECT),
        null,
        null,
        null);
  }

  /**
   * Both transfers admitted; the ledger-epoch source is {@code ledgerEpoch}, (always wired here).
   */
  private static Mempool held(AtomicLong ledgerEpoch) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] raw : List.of(A, B)) {
      for (Transaction.Input in : Mempool.Tx.decode(raw).transaction().readInputs()) {
        tip.put(in, UtxoEntry.ofCoin(5_000));
      }
    }
    Mempool mempool = new Mempool(tip, PARAMS, -1, 1 << 20);
    mempool.setProtocolMajor(10);
    mempool.setEpochOfSlot(slot -> slot / EPOCH_LENGTH);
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
