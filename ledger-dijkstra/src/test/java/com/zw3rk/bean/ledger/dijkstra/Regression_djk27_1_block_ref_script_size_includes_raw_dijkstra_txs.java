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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * DJK27-1 — a Dijkstra block's raw-parts transactions count toward the per-block reference-script
 * cap.
 *
 * <p>{@code LedgerValidator.totalRefScriptSizeInBlock} used to tally only {@code bt.decoded()}
 * transactions. A Dijkstra transaction whose body carries keys 23..27 (or whose witness set carries
 * a guarding redeemer / Plutus V4 script) is kept as raw parts ({@code !decoded()}) by {@code
 * ConwayBlockBody}, so its top-level reference scripts resolved to 0 and its top-level outputs (or
 * collateral return) never entered the block UTxO the tally threads — a block over the {@code
 * maxRefScriptSizePerBlock} cap validated clean.
 */
final class Regression_djk27_1_block_ref_script_size_includes_raw_dijkstra_txs {

  /** The governed per-block cap the fixtures judge against. */
  private static final long CAP = 204_800;

  private static final byte[] ADDRESS = DijkstraSubTxWire.enterpriseAddress();

  private static final byte[] PARENT_IN = DijkstraSubTxWire.filled(32, 0xA1);
  private static final byte[] SUB_IN = DijkstraSubTxWire.filled(32, 0xB2);
  private static final byte[] PLAIN_IN = DijkstraSubTxWire.filled(32, 0xC3);

  private static final TxLevelProjection PROJECTION = DijkstraTxLevels.of(LeiosPrototype.W42);

  @BeforeEach
  void armW42Projection() {
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.of(LeiosPrototype.W42));
  }

  @AfterEach
  void disarmProjection() {
    TxLevelProjection.resetForTesting();
  }

  // ---- (-) a raw-parts single-level transaction counts and rejects over the cap --------------

  @Test
  void minus_rawDirectDepositsTxRefScriptsAreCountedAndRejectedOverCap() {
    // A single-level body carrying direct_deposits (key 25) is Conway-undecodable, so the block
    // keeps it as raw parts — but its top-level input still resolves a 300 000-byte reference
    // script, over the 204 800-byte cap.
    ConwayBlockBody.BlockTransaction raw =
        rawTx(directDepositsBody(PARENT_IN, 0, ADDRESS, 700_000, 300_000), true);

    LedgerValidator validator = validator(refScriptUtxo(PARENT_IN, 0, 300_000), CAP);
    validator.setBlockEnforce(MonitoredRule.REF_SCRIPT_BLOCK_CAP, true);

    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> validator.checkBlockRefScriptSize(List.of(raw)),
            "a raw-parts Dijkstra transaction resolving 300 000 reference-script bytes must"
                + " reject against the 204 800-byte per-block cap");
    assertTrue(
        rejected.getMessage().contains("300000"),
        "the rejection names the tallied total, proving the raw transaction was measured: "
            + rejected.getMessage());
    assertTrue(
        rejected.getMessage().contains("BodyRefScriptsSizeTooBig"),
        "the rejection is the block-level cap violation: " + rejected.getMessage());
  }

  // ---- (-) same-block chaining resolves a raw transaction's created output --------------------

  @Test
  void minus_chainedRawTxOutputResolvesForLaterTx() {
    // txA is a raw-parts hierarchy (key 23) whose top-level output carries a 300 000-byte
    // reference script; txB is a raw-parts transaction spending that same-block output. Upstream
    // threads the top-level outputs through the block UTxO (Bbody.hs:371-384), so txB resolves
    // 300 000 bytes and the block rejects — even though txA's own inputs resolve nothing.
    byte[] sub =
        DijkstraSubTxWire.subTransaction(
            DijkstraSubTxWire.subTransactionBody(SUB_IN, 0, ADDRESS, 400_000));
    byte[] parentBody =
        DijkstraSubTxWire.body(
            Map.of(
                0, DijkstraSubTxWire.inputSet(PLAIN_IN, 0),
                1, DijkstraSubTxWire.outputs(txOutWithScriptRef(ADDRESS, 700_000, 300_000)),
                2, new CborWriter().writeUInt(300_000).toByteArray(),
                23, DijkstraSubTxWire.subTransactionSet(List.of(sub))));
    ConwayBlockBody.BlockTransaction txA = rawTx(parentBody, true);
    byte[] txAId = Blake2b.hash256(parentBody);

    // txB spends txA's output 0 (a same-block output carrying the script) and nothing else.
    ConwayBlockBody.BlockTransaction txB =
        rawTx(directDepositsBody(txAId, 0, ADDRESS, 600_000, 100_000), true);

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(new Transaction.Input(PLAIN_IN, 0), plainEntry());
    utxo.put(new Transaction.Input(SUB_IN, 0), plainEntry());
    LedgerValidator validator = validator(utxo, CAP);
    validator.setBlockEnforce(MonitoredRule.REF_SCRIPT_BLOCK_CAP, true);

    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> validator.checkBlockRefScriptSize(List.of(txA, txB)),
            "txB resolving txA's same-block 300 000-byte script output must reject");
    assertTrue(
        rejected.getMessage().contains("300000"),
        "the total is exactly the chained output's script — txA's own inputs resolved"
            + " nothing: "
            + rejected.getMessage());
  }

  // ---- (+) within the cap a raw transaction is accepted ---------------------------------------

  @Test
  void plus_withinCapAccepted() {
    // 100 000 reference-script bytes against the 204 800-byte cap: accepted, and counted without
    // a divergence.
    ConwayBlockBody.BlockTransaction raw =
        rawTx(directDepositsBody(PARENT_IN, 0, ADDRESS, 700_000, 300_000), true);

    LedgerValidator accepted = validator(refScriptUtxo(PARENT_IN, 0, 100_000), CAP);
    accepted.setBlockEnforce(MonitoredRule.REF_SCRIPT_BLOCK_CAP, true);
    assertDoesNotThrow(
        () -> accepted.checkBlockRefScriptSize(List.of(raw)),
        "100 000 bytes against the 204 800-byte cap must be accepted");

    // The tally is exact, not merely non-rejecting: at cap 99 999 the same block diverges in
    // monitor mode naming exactly 100 000 bytes.
    LedgerValidator counted = validator(refScriptUtxo(PARENT_IN, 0, 100_000), 99_999);
    counted.setBlockEnforce(MonitoredRule.REF_SCRIPT_BLOCK_CAP, false);
    assertDoesNotThrow(() -> counted.checkBlockRefScriptSize(List.of(raw)));
    List<String> details = counted.monitoredDivergenceDetails(MonitoredRule.REF_SCRIPT_BLOCK_CAP);
    assertEquals(1, details.size(), "the over-cap block is counted exactly once");
    assertTrue(
        details.get(0).contains("100000"),
        "the divergence names the tallied total: " + details.get(0));
  }

  @Test
  void plus_subLevelRefScriptsAreNotCountedAtTheTopLevel() {
    // Only the block's top-level transaction sequence counts (Bbody.hs txSeqBlockBodyL): the
    // sub-transaction's 500 000-byte reference script is not referenced at the top level, so a
    // hierarchy whose top spends plain inputs stays at 0 and is accepted.
    byte[] sub =
        DijkstraSubTxWire.subTransaction(
            DijkstraSubTxWire.subTransactionBody(SUB_IN, 0, ADDRESS, 400_000));
    byte[] parentBody =
        DijkstraSubTxWire.bodyWithSubTransactions(
            PLAIN_IN, 0, ADDRESS, 700_000, 300_000, List.of(sub));
    ConwayBlockBody.BlockTransaction raw = rawTx(parentBody, true);

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(new Transaction.Input(PLAIN_IN, 0), plainEntry());
    utxo.put(
        new Transaction.Input(SUB_IN, 0),
        new UtxoEntry(400_000, cred(), MultiAsset.EMPTY, 500_000));
    LedgerValidator validator = validator(utxo, CAP);
    validator.setBlockEnforce(MonitoredRule.REF_SCRIPT_BLOCK_CAP, true);

    assertDoesNotThrow(
        () -> validator.checkBlockRefScriptSize(List.of(raw)),
        "a sub-transaction input referenced only below the top level must not count");
    assertEquals(
        0,
        validator.monitoredDivergenceCount(MonitoredRule.REF_SCRIPT_BLOCK_CAP),
        "no divergence is counted either");
  }

  // ---- fixtures --------------------------------------------------------------------------------

  /** A raw-parts block transaction through the production W42 envelope path. */
  private static ConwayBlockBody.BlockTransaction rawTx(byte[] body, boolean valid) {
    byte[] encoded =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(body)
            .writeEncoded(DijkstraSubTxWire.emptyWitnessSet())
            .writeNull()
            .writeBool(valid)
            .toByteArray();
    ConwayBlockBody.BlockTransaction bt =
        ConwayBlockBody.decodeBlockTransaction(encoded, PROJECTION);
    assertFalse(bt.decoded(), "a Dijkstra-novelty body must be kept as raw parts");
    return bt;
  }

  /** A single-level body {@code {0: inputs, 1: outputs, 2: fee, 25: direct_deposits}}. */
  private static byte[] directDepositsBody(
      byte[] inputTxId, long index, byte[] address, long coin, long fee) {
    return DijkstraSubTxWire.body(
        Map.of(
            0, DijkstraSubTxWire.inputSet(inputTxId, index),
            1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(address, coin)),
            2, new CborWriter().writeUInt(fee).toByteArray(),
            25,
                new CborWriter()
                    .writeMapHeader(1)
                    .writeBytes(DijkstraSubTxWire.rewardAddress(0xE1))
                    .writeUInt(1_000)
                    .toByteArray()));
  }

  /** A Babbage map-form {@code TxOut} {@code {0: address, 1: coin, 3: script_ref}}. */
  private static byte[] txOutWithScriptRef(byte[] address, long coin, int scriptBytes) {
    byte[] script =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1) // PlutusV1
            .writeBytes(DijkstraSubTxWire.filled(scriptBytes, 0xAB))
            .toByteArray();
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(3)
        .writeTag(24)
        .writeBytes(script)
        .toByteArray();
  }

  private static LedgerValidator validator(Map<Transaction.Input, UtxoEntry> utxo, long blockCap) {
    LedgerValidator validator =
        new LedgerValidator(utxo, SnapshotLoader.protocolParamsFromArray(dijkstraArray(blockCap)));
    validator.setProtocolMajor(12);
    return validator;
  }

  private static Map<Transaction.Input, UtxoEntry> refScriptUtxo(
      byte[] txId, long index, int refScriptSize) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(txId, index),
        new UtxoEntry(1_000_000, cred(), MultiAsset.EMPTY, refScriptSize));
    return utxo;
  }

  private static UtxoEntry plainEntry() {
    return new UtxoEntry(1_000_000, cred(), MultiAsset.EMPTY, 0);
  }

  private static Credential cred() {
    return Credential.keyHash(Blake2b.hash224(DijkstraSubTxWire.filled(32, 0x42)));
  }

  /** A Dijkstra positional PParams array with the governed per-block ref-script cap at index 31. */
  private static byte[] dijkstraArray(long maxRefScriptSizePerBlock) {
    CborWriter w = new CborWriter().writeArrayHeader(35);
    w.writeUInt(0).writeUInt(0).writeUInt(90_112).writeUInt(0).writeUInt(1_100); // 0..4
    w.writeUInt(0).writeUInt(0).writeUInt(18).writeUInt(500); // 5..8
    rational(w, 3, 10); // 9
    rational(w, 3, 1000); // 10
    rational(w, 2, 10); // 11
    w.writeArrayHeader(2).writeUInt(12).writeUInt(0); // 12 protocolVersion
    w.writeUInt(170).writeUInt(0); // 13 minPoolCost, 14 coinsPerUTxOByte
    w.writeMapHeader(0); // 15 costModels
    w.writeArrayHeader(2); // 16 prices
    rational(w, 0, 1);
    rational(w, 0, 1);
    w.writeArrayHeader(2).writeUInt(14_000_000).writeUInt(10_000_000_000L); // 17
    w.writeArrayHeader(2).writeUInt(62_000_000).writeUInt(20_000_000_000L); // 18
    w.writeUInt(5_000).writeUInt(150).writeUInt(3); // 19..21
    for (int i = 22; i <= 26; i++) {
      w.writeUInt(0);
    }
    w.writeUInt(0).writeUInt(0).writeUInt(20); // 27..29
    rational(w, 0, 1); // 30 minFeeRefScriptCostPerByte (0: no surcharge)
    w.writeUInt(maxRefScriptSizePerBlock); // 31 maxRefScriptSizePerBlock (Word32)
    w.writeUInt(409_600); // 32 maxRefScriptSizePerTx (Word32)
    w.writeUInt(25_600); // 33 refScriptCostStride
    rational(w, 6, 5); // 34 refScriptCostMultiplier
    return w.toByteArray();
  }

  private static void rational(CborWriter w, long num, long den) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(num).writeUInt(den);
  }
}
