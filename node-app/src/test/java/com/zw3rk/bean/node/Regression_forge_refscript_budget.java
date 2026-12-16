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
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Regression (FORGE-REFSCRIPT-BUDGET) — the forge must not pack a block whose transactions resolve
 * more reference-script bytes than the per-block cap.
 *
 * <p><b>The defect.</b> Upstream BBODY rejects a block whose transactions resolve more than {@code
 * maxRefScriptSizePerBlock} bytes of reference scripts (cardano-ledger {@code a8202cd7f3}, {@code
 * Conway/Rules/Bbody.hs:323, 339-379}; 1 MiB in Conway, governed pparam 34 in Dijkstra). bean's
 * packer bounded only body bytes and execution units, so six transactions that each resolve the
 * per-transaction maximum of 204 800 bytes (1 228 800 in total) were packed into one body that
 * every stock node rejects.
 *
 * <p>Five such transactions (1 024 000 bytes) fit under 1 048 576; the sixth must be left for a
 * later block (here: the EB overflow share), and so must everything after it, as upstream's mempool
 * snapshot takes a prefix.
 */
final class Regression_forge_refscript_budget {

  private static final long SLOT = 1_000L;
  private static final int PER_TX_MAX = 204_800;

  @Test
  void aConwayForgeStopsAtTheOneMebibyteBudget() {
    List<byte[]> inputs = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      inputs.add(filled(32, 0x10 + i));
    }
    Mempool mempool = mempoolWith(inputs, PER_TX_MAX);
    AtomicReference<List<Mempool.Tx>> overflow = new AtomicReference<>();

    List<RawTx> body = supplier(mempool, overflow).apply(SLOT);

    assertEquals(
        5,
        body.size(),
        "5 x 204800 = 1024000 fits under 1048576; a sixth makes 1228800, a block BBODY rejects"
            + " (BodyRefScriptsSizeTooBig)");
    assertEquals(1, overflow.get().size(), "the sixth is left for the EB overflow share");
    assertArrayEquals(
        txId(inputs.get(5)), overflow.get().get(0).transaction().txId(), "the last one waits");
    assertEquals(6, mempool.size(), "the budget is a forge-time decision only");
  }

  @Test
  void theForgeStopsAtTheBudgetRatherThanSkippingPastIt() {
    List<byte[]> inputs = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      inputs.add(filled(32, 0x20 + i));
    }
    byte[] scriptless = filled(32, 0x2F);
    Map<Transaction.Input, UtxoEntry> tip = tipWith(inputs, PER_TX_MAX);
    tip.put(new Transaction.Input(scriptless, 0), UtxoEntry.ofCoin(5_000));
    Mempool mempool = admitAll(tip, append(inputs, scriptless));

    List<RawTx> body = supplier(mempool, new AtomicReference<>()).apply(SLOT);

    assertEquals(
        5,
        body.size(),
        "a script-free transaction queued after the one that hits the budget waits as well");
  }

  @Test
  void underTheBudgetEveryTransactionRides() {
    List<byte[]> inputs = new ArrayList<>();
    for (int i = 0; i < 5; i++) {
      inputs.add(filled(32, 0x30 + i));
    }
    Mempool mempool = mempoolWith(inputs, PER_TX_MAX);

    List<RawTx> body = supplier(mempool, new AtomicReference<>()).apply(SLOT);

    assertEquals(5, body.size(), "1024000 bytes is within 1048576");
  }

  @Test
  void aDijkstraForgeBudgetsAgainstTheGovernedParameter() {
    List<byte[]> inputs = new ArrayList<>();
    for (int i = 0; i < 6; i++) {
      inputs.add(filled(32, 0x40 + i));
    }
    Map<Transaction.Input, UtxoEntry> tip = tipWith(inputs, PER_TX_MAX);
    List<Mempool.Tx> candidates = new ArrayList<>();
    for (byte[] in : inputs) {
      candidates.add(Mempool.Tx.decode(tx(in)));
    }
    int dijkstra = Era.DIJKSTRA.protocolMajorLow();

    ProtocolParams lowered = SnapshotLoader.protocolParamsFromArray(dijkstraArray(409_600));
    assertEquals(409_600, lowered.refScriptSizeCapPerBlock(), "index 31 is decoded");
    assertEquals(
        2,
        ProducerWiring.retainWithinRefScriptBudget(
                candidates, dijkstra, state(tip, lowered), SLOT, null)
            .size(),
        "a governed cap of 409600 admits exactly two 204800-byte transactions");

    ProtocolParams raised = SnapshotLoader.protocolParamsFromArray(dijkstraArray(2_097_152));
    assertEquals(
        6,
        ProducerWiring.retainWithinRefScriptBudget(
                candidates, dijkstra, state(tip, raised), SLOT, null)
            .size(),
        "a governed cap of 2 MiB is not Conway's constant 1 MiB");

    ProtocolParams conway = SnapshotLoader.protocolParamsFromArray(conwayArray());
    assertEquals(
        5,
        ProducerWiring.retainWithinRefScriptBudget(
                candidates, Era.CONWAY.protocolMajorLow(), state(tip, conway), SLOT, null)
            .size(),
        "a Conway array has no index 31: the constant 1 MiB applies");
  }

  // ---- consensus#2580 (rc-2026w50): sub-transaction reference scripts count ------------------

  @Test
  void aDijkstraBatchCountsItsSubTransactionsReferenceScripts() {
    byte[] top1 = filled(32, 0x51);
    byte[] sub1 = filled(32, 0x52);
    byte[] top2 = filled(32, 0x53);
    byte[] sub2 = filled(32, 0x54);
    Map<Transaction.Input, UtxoEntry> tip = tipWith(List.of(top1, sub1, top2, sub2), PER_TX_MAX);
    List<Mempool.Tx> batches = List.of(batch(top1, sub1), batch(top2, sub2));
    int dijkstra = Era.DIJKSTRA.protocolMajorLow();
    ProtocolParams pp = SnapshotLoader.protocolParamsFromArray(dijkstraArray(409_600));

    // Each batch costs batchNonDistinctRefScriptsSize = 204800 (top) + 204800 (sub) = 409600,
    // so the governed per-block cap admits exactly one batch. Counting the top level alone
    // would wrongly admit both (2 x 204800 = 409600).
    assertEquals(
        1,
        ProducerWiring.retainWithinRefScriptBudget(
                batches, dijkstra, state(tip, pp), SLOT, null)
            .size(),
        "the RB budget charges the whole batch, sub-transactions included (#2580)");
    assertEquals(
        1,
        ProducerWiring.retainWithinEbRefScriptBudget(
                batches, List.of(), dijkstra, state(tip, pp), 409_600, SLOT, null)
            .size(),
        "the EB budget charges the whole batch, sub-transactions included (#2580)");
  }

  /** A two-level Dijkstra batch: {@code subInput} at the sub level, {@code topInput} on top. */
  private static Mempool.Tx batch(byte[] topInput, byte[] subInput) {
    Mempool.Tx top = Mempool.Tx.decode(tx(topInput));
    Mempool.Tx sub = Mempool.Tx.decode(tx(subInput));
    return new Mempool.Tx(
        top.transaction(),
        top.witnessSet(),
        top.rawBody(),
        top.rawWitnessSet(),
        top.rawAuxiliaryData(),
        top.standalone(),
        top.valid(),
        top.size(),
        top.withdrawalRule(),
        List.of(
            com.zw3rk.bean.ledger.conway.TxLevelProjection.TxLevel.of(sub.transaction()),
            com.zw3rk.bean.ledger.conway.TxLevelProjection.TxLevel.of(top.transaction())));
  }

  // ── harness ───────────────────────────────────────────────────────────────────────────────────

  private static java.util.function.LongFunction<List<RawTx>> supplier(
      Mempool mempool, AtomicReference<List<Mempool.Tx>> overflow) {
    return ProducerWiring.productionForgeBodySupplier(
        mempool,
        new AtomicBoolean(),
        () -> new BlockPacker.Limits(1 << 20, 0, 0),
        () -> Era.CONWAY.protocolMajorLow(),
        null,
        null,
        overflow,
        new AtomicReference<>(ForgeTelemetrySink.DIRECT));
  }

  private static Mempool.ForgeValidationState state(
      Map<Transaction.Input, UtxoEntry> tip, ProtocolParams pp) {
    return new Mempool.ForgeValidationState(tip, pp, null, false, null, false, -1);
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

  private static Mempool mempoolWith(List<byte[]> inputs, int refScriptSize) {
    return admitAll(tipWith(inputs, refScriptSize), inputs);
  }

  /** Admit one transaction spending each of {@code inputs}#0, in order. */
  private static Mempool admitAll(Map<Transaction.Input, UtxoEntry> tip, List<byte[]> inputs) {
    // slot -1 ("unknown"): admission's interval check is a no-op, as in the M-FORGEDEP regression.
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    for (byte[] in : inputs) {
      Mempool.Result admitted = mempool.admit(tx(in));
      assertTrue(
          admitted instanceof Mempool.Accepted, "fixture: the mempool admits it: " + admitted);
    }
    assertEquals(inputs.size(), mempool.size(), "fixture: every candidate is held");
    return mempool;
  }

  private static List<byte[]> append(List<byte[]> list, byte[] last) {
    List<byte[]> out = new ArrayList<>(list);
    out.add(last);
    return out;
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

  /** The 31 Conway positional fields (0..30), as the RUL-81 regression encodes them. */
  private static CborWriter conwayFields(CborWriter w) {
    w.writeUInt(0); // 0  minFeeA
    w.writeUInt(0); // 1  minFeeB
    w.writeUInt(90_112); // 2  maxBlockBodySize
    w.writeUInt(16_384); // 3  maxTxSize
    w.writeUInt(1_100); // 4  maxBlockHeaderSize
    w.writeUInt(0); // 5  keyDeposit
    w.writeUInt(0); // 6  poolDeposit
    w.writeUInt(18); // 7  eMax
    w.writeUInt(500); // 8  nOpt
    rational(w, 3, 10); // 9  a0
    rational(w, 3, 1000); // 10 rho
    rational(w, 2, 10); // 11 tau
    w.writeArrayHeader(2).writeUInt(12).writeUInt(0); // 12 protocolVersion
    w.writeUInt(170); // 13 minPoolCost
    w.writeUInt(0); // 14 coinsPerUTxOByte
    w.writeMapHeader(0); // 15 costModels
    w.writeArrayHeader(2); // 16 prices
    rational(w, 0, 1);
    rational(w, 0, 1);
    w.writeArrayHeader(2).writeUInt(14_000_000).writeUInt(10_000_000_000L); // 17 maxTxExUnits
    w.writeArrayHeader(2).writeUInt(62_000_000).writeUInt(20_000_000_000L); // 18 maxBlockExUnits
    w.writeUInt(5_000); // 19 maxValSize
    w.writeUInt(150); // 20 collateralPercentage
    w.writeUInt(3); // 21 maxCollateralInputs
    for (int i = 22; i <= 26; i++) {
      w.writeUInt(0); // 22 poolVotingThresholds .. 26 govActionLifetime
    }
    w.writeUInt(0); // 27 govActionDeposit
    w.writeUInt(0); // 28 dRepDeposit
    w.writeUInt(20); // 29 dRepActivity
    rational(w, 15, 1); // 30 minFeeRefScriptCostPerByte
    return w;
  }

  private static byte[] conwayArray() {
    return conwayFields(new CborWriter().writeArrayHeader(31)).toByteArray();
  }

  /** A Dijkstra positional array: Conway 0..30, then update keys 34..37 at indices 31..34. */
  private static byte[] dijkstraArray(long maxRefScriptSizePerBlock) {
    CborWriter w = conwayFields(new CborWriter().writeArrayHeader(35));
    w.writeUInt(maxRefScriptSizePerBlock); // 31 maxRefScriptSizePerBlock (key 34)
    w.writeUInt(204_800); // 32 maxRefScriptSizePerTx (key 35)
    w.writeUInt(25_600); // 33 refScriptCostStride (key 36)
    rational(w, 6, 5); // 34 refScriptCostMultiplier (key 37)
    return w.toByteArray();
  }

  private static void rational(CborWriter w, long num, long den) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(num).writeUInt(den);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
