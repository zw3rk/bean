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

import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.bodyId;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.bodyWithSubTransactions;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.conwayShapedBody;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.payCred;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.subTransactionBody;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.tx3;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.viewOf;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.vkey;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.vkeyWitnessSet;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * RUL-81 — Dijkstra's reference-script cap is batch-scoped and governed.
 *
 * <p>Upstream (cardano-ledger {@code 9edd1c66}) {@code Dijkstra/Rules/Ledger.hs:315-330, :397}:
 *
 * <pre>{@code
 * validateAllRefScriptSize pp utxo tx =
 *   let totalRefScriptSize = batchNonDistinctRefScriptsSize utxo tx
 *       maxRefScriptSizePerTx = fromIntegral @Word32 @Int $ pp ^. ppMaxRefScriptSizePerTxG
 *    in failureUnless (totalRefScriptSize <= maxRefScriptSizePerTx) ...
 * }</pre>
 *
 * with {@code batchNonDistinctRefScriptsSize} ({@code Dijkstra/UTxO.hs:262-275}) the top
 * transaction's {@code txNonDistinctRefScriptsSize} plus each sub-transaction's, each measured
 * against the ORIGINAL UTxO. bean measured the parent level alone, against Conway's constant.
 */
final class Regression_rul81_batch_scoped_ref_script_cap {

  private static final byte[] ADDRESS = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);

  /** No field 35 in the array: the Conway constant 204 800 applies. */
  private static final ProtocolParams CONWAY_SHAPED = new ProtocolParams(0, 0);

  // ---- (-) the sub level's reference scripts count toward the cap -----------------------------

  @Test
  void parentAndSubReferenceScriptsAreSummedAgainstTheCap() {
    // 150 000 + 150 000 = 300 000 > 204 800. Each level alone is under the cap, so a parent-only
    // measure accepts what the network rejects.
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> validator(CONWAY_SHAPED, 150_000, 150_000).validate(hierarchy()));
    assertEquals(
        new ConwayApplyTxErr.RefScriptsSizeTooBig(300_000, 204_800),
        rejected.structuredError().orElse(null),
        rejected.getMessage());
  }

  // ---- (+) a batch exactly at the cap is accepted ----------------------------------------------

  @Test
  void aBatchExactlyAtTheCapIsAccepted() {
    assertDoesNotThrow(() -> validator(CONWAY_SHAPED, 100_000, 104_800).validate(hierarchy()));
  }

  // ---- (+) a governance raise relaxes the batch bound ------------------------------------------

  @Test
  void aGovernedRaiseAdmitsABatchAboveTheConwayConstant() {
    ProtocolParams raised = SnapshotLoader.protocolParamsFromArray(dijkstraArray(409_600));
    assertDoesNotThrow(() -> validator(raised, 150_000, 150_000).validate(hierarchy()));
  }

  @Test
  void aGovernedRaiseAdmitsASingleLevelTransactionAboveTheConwayConstant() {
    ProtocolParams raised = SnapshotLoader.protocolParamsFromArray(dijkstraArray(409_600));
    byte[] parentIn = filled(32, 0xA1);
    byte[] body = conwayShapedBody(parentIn, 0, ADDRESS, 700_000, 300_000);
    byte[] tx = tx3(body, vkeyWitnessSet(vkey(), bodyId(body)));
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(parentIn, 0),
        new UtxoEntry(1_000_000, payCred(), MultiAsset.EMPTY, 300_000));
    assertDoesNotThrow(
        () -> new DijkstraLedgerValidator(viewOf(utxo), raised).validate(decode(tx)));
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static final byte[] PARENT_IN = filled(32, 0xA1);
  private static final byte[] SUB_IN = filled(32, 0xB2);

  /** Parent spends PARENT_IN (1 000 000), sub spends SUB_IN (400 000); both conserve. */
  private static DijkstraTx.DecodedTransaction hierarchy() {
    byte[] subBody = subTransactionBody(SUB_IN, 0, ADDRESS, 400_000);
    byte[] sub = tx3(subBody, vkeyWitnessSet(vkey(), bodyId(subBody)));
    byte[] body = bodyWithSubTransactions(PARENT_IN, 0, ADDRESS, 700_000, 300_000, List.of(sub));
    return decode(tx3(body, vkeyWitnessSet(vkey(), bodyId(body))));
  }

  private static DijkstraLedgerValidator validator(
      ProtocolParams pp, int parentRefScripts, int subRefScripts) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(PARENT_IN, 0),
        new UtxoEntry(1_000_000, payCred(), MultiAsset.EMPTY, parentRefScripts));
    utxo.put(
        new Transaction.Input(SUB_IN, 0),
        new UtxoEntry(400_000, payCred(), MultiAsset.EMPTY, subRefScripts));
    return new DijkstraLedgerValidator(viewOf(utxo), pp);
  }

  private static DijkstraTx.DecodedTransaction decode(byte[] tx) {
    return DijkstraTx.decodeTransaction(tx);
  }

  /** A Dijkstra positional PParams array: Conway 0..30, then keys 34..37 at indices 31..34. */
  private static byte[] dijkstraArray(long maxRefScriptSizePerTx) {
    CborWriter w = new CborWriter().writeArrayHeader(35);
    w.writeUInt(0).writeUInt(0).writeUInt(90_112).writeUInt(16_384).writeUInt(1_100); // 0..4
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
    w.writeUInt(1_048_576); // 31 maxRefScriptSizePerBlock
    w.writeUInt(maxRefScriptSizePerTx); // 32 maxRefScriptSizePerTx
    w.writeUInt(25_600); // 33 refScriptCostStride
    rational(w, 6, 5); // 34 refScriptCostMultiplier
    return w.toByteArray();
  }

  private static void rational(CborWriter w, long num, long den) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(num).writeUInt(den);
  }
}
