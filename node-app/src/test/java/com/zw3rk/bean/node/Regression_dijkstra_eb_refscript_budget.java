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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.genesis.DijkstraGenesis.LeiosGenesisParams;
import com.zw3rk.bean.node.leios.LeiosParamsSchedule;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Regression (DIJKSTRA-REFSCRIPT-CAPS item 2) — the forge's EB overflow share must stop at the
 * endorser block's reference-script cap.
 *
 * <p><b>The defect.</b> Dijkstra governs a separate cap for an endorser block, {@code
 * maxRefScriptSizePerEndorserBlock} (update key 48, served-array index 45; cardano-ledger {@code
 * Dijkstra/PParams.hs:857-868}). Upstream's Leios forge fills the EB with the longest run of
 * mempool transactions after the RB's share that fits {@code ebCapacityTxMeasure}, whose
 * reference-script component is that parameter (ouroboros-consensus {@code 27fa649f}, the {@code
 * prototype-2026w38a} pin: {@code NodeKernel/Forge.hs:739-751}, {@code
 * Mempool/Impl/Common.hs:597-600}, {@code Shelley/Ledger/Mempool.hs:858-874}). bean handed the
 * whole overflow to the EB forge, bounded only by EB transaction bytes and reference count.
 *
 * <p>magic-164 runs {@code maxRefScriptSizePerEndorserBlock = 4000000} with {@code
 * maxEndorserBlockTxsSize = 1000000}: twenty small transactions that each resolve the 204 800-byte
 * per-transaction maximum reach the cap long before the byte budget.
 */
final class Regression_dijkstra_eb_refscript_budget {

  private static final long SLOT = 1_000L;
  private static final int PER_TX_MAX = 204_800;
  private static final long MAGIC_164_EB_CAP = 4_000_000L;

  @Test
  void theEbShareStopsAtTheEbCap() {
    List<byte[]> inputs = inputs(0x10, 30);
    Mempool mempool = admitAll(tipWith(inputs, PER_TX_MAX), inputs);
    AtomicReference<List<Mempool.Tx>> overflow = new AtomicReference<>();

    List<RawTx> body =
        supplier(mempool, overflow, new BlockPacker.Limits(1 << 20, 0, 0), slot -> MAGIC_164_EB_CAP)
            .apply(SLOT);

    assertEquals(5, body.size(), "the RB budget (1 MiB) takes five, as before");
    assertEquals(
        19,
        overflow.get().size(),
        "19 x 204800 = 3891200 fits the 4000000-byte EB cap; a twentieth makes 4096000");
    assertArrayEquals(
        txId(inputs.get(5)),
        overflow.get().get(0).transaction().txId(),
        "the EB share is still the run that follows the RB's, in mempool order");
    assertArrayEquals(txId(inputs.get(23)), overflow.get().get(18).transaction().txId());
    assertEquals(30, mempool.size(), "the cap is a forge-time decision only");
  }

  @Test
  void aChildWhoseParentFellPastTheCapIsHeldBack() {
    byte[] heavyA = filled(32, 0x41);
    byte[] heavyB = filled(32, 0x42);
    byte[] parentIn = filled(32, 0x43);
    Map<Transaction.Input, UtxoEntry> tip = tipWith(List.of(heavyA, heavyB), PER_TX_MAX);
    tip.put(new Transaction.Input(parentIn, 0), UtxoEntry.ofCoin(5_000));
    Mempool.Tx first = Mempool.Tx.decode(tx(heavyA));
    Mempool.Tx parent = Mempool.Tx.decode(tx(parentIn));
    // Re-admission can queue a child ahead of its parent; the cut then lands between them.
    Mempool.Tx child = Mempool.Tx.decode(tx(parent.transaction().txId()));
    Mempool.Tx second = Mempool.Tx.decode(tx(heavyB));

    List<Mempool.Tx> kept =
        ProducerWiring.retainWithinEbRefScriptBudget(
            List.of(first, child, second, parent),
            List.of(),
            Era.DIJKSTRA.protocolMajorLow(),
            state(tip),
            300_000,
            SLOT,
            null);

    assertEquals(1, kept.size(), "the second heavy tx overflows; the child's parent is past it");
    assertArrayEquals(first.transaction().txId(), kept.get(0).transaction().txId());
  }

  @Test
  void theRbBodyResolvesButDoesNotCountAgainstTheEb() {
    List<byte[]> inputs = inputs(0x50, 3);
    Map<Transaction.Input, UtxoEntry> tip = tipWith(inputs, PER_TX_MAX);
    List<Mempool.Tx> txs = new ArrayList<>();
    for (byte[] in : inputs) {
      txs.add(Mempool.Tx.decode(tx(in)));
    }

    List<Mempool.Tx> kept =
        ProducerWiring.retainWithinEbRefScriptBudget(
            txs.subList(1, 3),
            txs.subList(0, 1),
            Era.DIJKSTRA.protocolMajorLow(),
            state(tip),
            2L * PER_TX_MAX,
            SLOT,
            null);

    assertEquals(2, kept.size(), "the RB's 204800 bytes are the RB's, not the EB's");
  }

  /**
   * The magic-164 producer forges normal-sized Dijkstra RBs and EBs. Under the caps, the body and
   * the EB share must be exactly what the packer and the uncapped split give.
   */
  @Test
  void aNormalForgeUnderTheCapsIsUnchanged() {
    List<byte[]> inputs = inputs(0x60, 40);
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (int i = 0; i < inputs.size(); i++) {
      int refScript = i % 4 == 0 ? 20_000 : 0; // one in four reads a 20 kB script
      tip.put(
          new Transaction.Input(inputs.get(i), 0),
          new UtxoEntry(5_000L, null, MultiAsset.EMPTY, refScript));
    }
    Mempool mempool = admitAll(tip, inputs);
    BlockPacker.Limits limits = new BlockPacker.Limits(2_000, 0, 0);

    AtomicReference<List<Mempool.Tx>> uncapped = new AtomicReference<>();
    List<RawTx> uncappedBody = supplier(mempool, uncapped, limits, null).apply(SLOT);
    AtomicReference<List<Mempool.Tx>> capped = new AtomicReference<>();
    List<RawTx> cappedBody =
        supplier(mempool, capped, limits, slot -> MAGIC_164_EB_CAP).apply(SLOT);

    BlockPacker.Packed<Mempool.Tx> plain =
        ProducerWiring.packMempoolSnapshotForForge(mempool.forgeSnapshot(), limits);
    assertTrue(plain.rawTxs().size() > 0 && plain.rawTxs().size() < 40, "fixture: a real split");
    assertEquals(bodies(plain.rawTxs()), bodies(uncappedBody), "RB = the plain packer's body");
    assertEquals(bodies(uncappedBody), bodies(cappedBody), "the EB cap leaves the RB alone");
    assertEquals(40 - plain.rawTxs().size(), capped.get().size(), "every other tx rides the EB");
    assertEquals(ids(uncapped.get()), ids(capped.get()), "the same EB transactions, same order");
  }

  @Test
  void theScheduleFollowsAnEnactedKey48() {
    LeiosGenesisParams genesis =
        new LeiosGenesisParams(
            1_000,
            4_000,
            7_000,
            900,
            new Ratio(BigInteger.valueOf(3), BigInteger.valueOf(4)),
            100_000,
            1_000_000,
            310_000_000,
            100_000_000_000L,
            MAGIC_164_EB_CAP);
    LeiosParamsSchedule schedule = new LeiosParamsSchedule(genesis, 1_000, 90_112);
    byte[] update =
        new CborWriter().writeMapHeader(1).writeUInt(48).writeUInt(409_600).toByteArray();

    schedule.enact(5, List.of(update));

    assertEquals(MAGIC_164_EB_CAP, schedule.maxRefScriptSizePerEbFor(4), "genesis value");
    assertEquals(409_600, schedule.maxRefScriptSizePerEbFor(5), "enacted entering epoch 5");
    assertEquals(409_600, schedule.maxRefScriptSizePerEbFor(9), "and in force after");
  }

  // ── harness ───────────────────────────────────────────────────────────────────────────────────

  private static java.util.function.LongFunction<List<RawTx>> supplier(
      Mempool mempool,
      AtomicReference<List<Mempool.Tx>> overflow,
      BlockPacker.Limits limits,
      java.util.function.LongUnaryOperator ebCap) {
    return ProducerWiring.productionForgeBodySupplier(
        mempool,
        new AtomicBoolean(),
        () -> limits,
        () -> Era.DIJKSTRA.protocolMajorLow(),
        null,
        null,
        overflow,
        new AtomicReference<>(ForgeTelemetrySink.DIRECT),
        null,
        ebCap);
  }

  private static Mempool.ForgeValidationState state(Map<Transaction.Input, UtxoEntry> tip) {
    return new Mempool.ForgeValidationState(
        tip, new ProtocolParams(0, 0), null, false, null, false, -1);
  }

  private static List<byte[]> inputs(int first, int n) {
    List<byte[]> inputs = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      inputs.add(filled(32, first + i));
    }
    return inputs;
  }

  /** A tip holding each of {@code inputs}#0 with a {@code refScriptSize}-byte reference script. */
  private static Map<Transaction.Input, UtxoEntry> tipWith(List<byte[]> inputs, int refScriptSize) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] id : inputs) {
      tip.put(
          new Transaction.Input(id, 0),
          new UtxoEntry(5_000L, null, MultiAsset.EMPTY, refScriptSize));
    }
    return tip;
  }

  /** Admit one transaction spending each of {@code inputs}#0, in order. */
  private static Mempool admitAll(Map<Transaction.Input, UtxoEntry> tip, List<byte[]> inputs) {
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    // CN19: this fixture is the Leios case — the mempool holds more reference-script bytes than
    // twice the ranking block's cap (the endorser block's share); MempoolBoot unbinds these
    // budgets on a Leios node.
    mempool.setExtraDimensionBudgets(false);
    for (byte[] in : inputs) {
      Mempool.Result admitted = mempool.admit(tx(in));
      assertTrue(
          admitted instanceof Mempool.Accepted, "fixture: the mempool admits it: " + admitted);
    }
    assertEquals(inputs.size(), mempool.size(), "fixture: every candidate is held");
    return mempool;
  }

  private static List<String> bodies(List<RawTx> txs) {
    return txs.stream().map(t -> HexFormat.of().formatHex(t.body())).toList();
  }

  private static List<String> ids(List<Mempool.Tx> txs) {
    return txs.stream().map(t -> HexFormat.of().formatHex(t.transaction().txId())).toList();
  }

  private static byte[] txId(byte[] inputId) {
    return Mempool.Tx.decode(tx(inputId)).transaction().txId();
  }

  /** Spends {@code inputId}#0 into one 5 000-lovelace enterprise-key output at zero fee. */
  private static byte[] tx(byte[] inputId) {
    byte[] address = new byte[29];
    address[0] = 0x60; // enterprise, key hash, network 0
    byte[] body =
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
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(5_000)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
