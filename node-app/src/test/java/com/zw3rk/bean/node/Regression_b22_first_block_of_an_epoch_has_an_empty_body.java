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
import com.zw3rk.bean.consensus.BlockForge;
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
import org.junit.jupiter.api.Test;

/**
 * NDC-B22 (owner decision "Empty body"): when the forging slot's epoch is ahead of the epoch the
 * ledger has reached, the production body supplier returns an EMPTY body, empties the captured EB
 * overflow (the announce source then yields nil header field 11: no EB), counts it and logs it. The
 * first block of epoch E forged from an E-1 parent otherwise carries transactions judged against
 * the un-ticked E-1 ledger (upstream ticks first: ouroboros-consensus {@code
 * NodeKernel.hs:672-701}, {@code applyChainTick}, then {@code getSnapshotFor}).
 *
 * <p>Downstream of the captured overflow the EB wire is pinned by {@code
 * LeiosProducerServiceAnnounceTest.emptyOverflowAnnouncesNothing} (an empty overflow announces
 * nothing and leaves the mempool untouched) and {@code
 * Regression_respin_announce_arm.noOverflowAndLegacyV1StayNil} (an empty announce source leaves
 * header field 11 nil).
 *
 * <p>Fixture: two held plain transfers in epoch {@value #STATE_EPOCH}; the ledger-epoch source is a
 * holder the test moves, as the ledger tracker moves when it applies the first block of an epoch.
 */
final class Regression_b22_first_block_of_an_epoch_has_an_empty_body {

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

  /** (−) The first block of the next epoch has an empty body; the mempool still holds both. */
  @Test
  void theFirstBlockOfTheNextEpochHasAnEmptyBody() {
    AtomicLong ledgerEpoch = new AtomicLong(STATE_EPOCH);
    Mempool mempool = held(ledgerEpoch, true);
    LongFunction<List<RawTx>> supplier = supplier(mempool, UNLIMITED, new AtomicReference<>());

    @SuppressWarnings("unchecked")
    List<RawTx>[] body = new List[1];
    Logged log = logged(() -> body[0] = supplier.apply(BOUNDARY));

    assertTrue(body[0].isEmpty(), "nothing is signed at the first slot of E from an E-1 parent");
    assertEquals(2, mempool.size(), "a forge-time decision: nothing is dropped from the mempool");
    assertEquals(1L, mempool.registrationRefusals().boundaryEmptyBodies());
    assertTrue(log.out().contains("NDC-B22"), log.out());
    assertTrue(log.out().contains("boundaryEmpty=1"), log.out());
    assertTrue(log.out().contains("EMPTY body"), log.out());
    assertFalse(log.err().contains("SECOND consecutive"), log.err());
  }

  /**
   * (−) Owner test 4: no EB is announced at that slot. The supplier empties the captured overflow
   * (a sentinel is planted first, so this has teeth); the announce source consumes exactly that
   * list. Control: one slot earlier, in the state's epoch, a body cap that holds one of the two
   * transfers leaves the other in the overflow, so the capture is live.
   */
  @Test
  void noEbIsAnnouncedAtThatSlot() {
    AtomicLong ledgerEpoch = new AtomicLong(STATE_EPOCH);
    Mempool mempool = held(ledgerEpoch, true);
    List<Mempool.Tx> sentinel = mempool.forgeSnapshot();
    assertEquals(2, sentinel.size(), "fixture: both held");
    AtomicReference<List<Mempool.Tx>> overflow = new AtomicReference<>(sentinel);

    // Control first: the body cap fits one transfer, the other overflows to the EB.
    long oneTx = BlockForge.body(List.of(oneRaw(mempool))).size();
    overflow.set(sentinel);
    List<RawTx> capped =
        supplier(mempool, new BlockPacker.Limits(oneTx, 0, 0), overflow).apply(BOUNDARY - 1);
    assertEquals(1, capped.size(), "control: the cap holds exactly one transfer");
    assertEquals(1, overflow.get().size(), "control: the other one overflows to the EB");

    // At the boundary the same cap packs nothing and the overflow is emptied.
    overflow.set(sentinel);
    List<RawTx> body =
        supplier(mempool, new BlockPacker.Limits(oneTx, 0, 0), overflow).apply(BOUNDARY);
    assertTrue(body.isEmpty());
    assertTrue(overflow.get().isEmpty(), "no transaction rides an EB announced at that slot");
  }

  /** (+) A slot in the state's own epoch packs both, as before. */
  @Test
  void aSlotInTheStatesEpochPacks() {
    Mempool mempool = held(new AtomicLong(STATE_EPOCH), true);

    assertEquals(
        2, supplier(mempool, UNLIMITED, new AtomicReference<>()).apply(BOUNDARY - 1).size());
    assertEquals(0L, mempool.registrationRefusals().boundaryEmptyBodies());
  }

  /**
   * (+) Owner test 2: once the ledger has crossed (it applies the first block of E), the slots of E
   * forge normally, the boundary slot itself included.
   */
  @Test
  void aLaterSlotOfTheNewEpochForgesNormally() {
    AtomicLong ledgerEpoch = new AtomicLong(STATE_EPOCH);
    Mempool mempool = held(ledgerEpoch, true);
    LongFunction<List<RawTx>> supplier = supplier(mempool, UNLIMITED, new AtomicReference<>());
    assertTrue(supplier.apply(BOUNDARY + 1).isEmpty(), "before the crossing block: empty");

    ledgerEpoch.set(STATE_EPOCH + 1); // the crossing block was applied

    assertEquals(2, supplier.apply(BOUNDARY + 1).size());
    assertEquals(2, supplier.apply(BOUNDARY).size());
  }

  /**
   * (+) A second consecutive empty body for the same ledger epoch is a WARNING (bean's own crossing
   * block did not advance the ledger); a body that packs resets it.
   */
  @Test
  void theSecondConsecutiveEmptyBodyIsAWarning() {
    AtomicLong ledgerEpoch = new AtomicLong(STATE_EPOCH);
    Mempool mempool = held(ledgerEpoch, true);
    LongFunction<List<RawTx>> supplier = supplier(mempool, UNLIMITED, new AtomicReference<>());

    Logged first = logged(() -> supplier.apply(BOUNDARY));
    assertTrue(first.out().contains("NDC-B22"), "INFO: " + first.out());
    assertFalse(first.err().contains("SECOND consecutive"), first.err());

    Logged second = logged(() -> supplier.apply(BOUNDARY + 20));
    assertTrue(second.err().contains("SECOND consecutive"), "WARNING: " + second.err());
    assertTrue(second.err().contains("boundaryEmpty=2"), second.err());

    ledgerEpoch.set(STATE_EPOCH + 1);
    assertEquals(2, supplier.apply(BOUNDARY + 40).size(), "the ledger crossed: packs, resets");

    Logged afterReset = logged(() -> supplier.apply(BOUNDARY + 100)); // epoch 6, ledger in 5
    assertTrue(afterReset.out().contains("boundaryEmpty=3"), afterReset.out());
    assertFalse(afterReset.err().contains("SECOND consecutive"), afterReset.err());
  }

  /**
   * (+) Fixture compatibility: with no ledger-epoch source, or no slot-to-epoch map, the epoch
   * relation is unknown and the supplier packs (a production producer has both, see {@code
   * Regression_b22_every_boot_arm_wires_the_forge_epoch}).
   */
  @Test
  void withoutALedgerSourceOrAMapTheSupplierPacks() {
    Mempool noSource = held(null, true);
    assertEquals(2, supplier(noSource, UNLIMITED, new AtomicReference<>()).apply(BOUNDARY).size());

    Mempool noMap = held(new AtomicLong(STATE_EPOCH), false);
    assertEquals(2, supplier(noMap, UNLIMITED, new AtomicReference<>()).apply(BOUNDARY).size());
  }

  /**
   * (+) The safety net: an armed mempool whose epoch relation is unknown logs one WARNING per
   * supplier saying the empty-body rule is inert. A production producer cannot reach it.
   */
  @Test
  void theUnknownEpochWarningFiresOncePerSupplier() {
    Mempool noMap = held(new AtomicLong(STATE_EPOCH), false);
    LongFunction<List<RawTx>> supplier = supplier(noMap, UNLIMITED, new AtomicReference<>());

    Logged first = logged(() -> supplier.apply(BOUNDARY));
    Logged second = logged(() -> supplier.apply(BOUNDARY + 1));

    assertTrue(first.err().contains("NDC-B22 empty-body rule is inert"), first.err());
    assertTrue(first.err().contains("map=false, source=true"), first.err());
    assertFalse(second.err().contains("empty-body rule is inert"), second.err());
  }

  // ── harness ───────────────────────────────────────────────────────────────────────────────────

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

  /**
   * Both transfers admitted; the ledger-epoch source is {@code ledgerEpoch}, or unwired if null.
   */
  private static Mempool held(AtomicLong ledgerEpoch, boolean withMap) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] raw : List.of(A, B)) {
      for (Transaction.Input in : Mempool.Tx.decode(raw).transaction().readInputs()) {
        tip.put(in, UtxoEntry.ofCoin(5_000));
      }
    }
    Mempool mempool = new Mempool(tip, PARAMS, -1, 1 << 20);
    mempool.setProtocolMajor(10);
    if (withMap) {
      mempool.setEpochOfSlot(slot -> slot / EPOCH_LENGTH);
    }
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
