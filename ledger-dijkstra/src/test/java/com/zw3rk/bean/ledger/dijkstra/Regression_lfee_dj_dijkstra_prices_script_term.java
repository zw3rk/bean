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

import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.SEED;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * L-FEE-DJ — the L-FEE fix (price the declared execution units into the minimum fee) was not
 * applied on the Dijkstra path. {@code DijkstraLedgerValidator} called the two-argument {@code
 * requireFeeAndSize(tx, size)} on both the single-level and the sub-transaction path, which prices
 * no {@code txscriptfee}: Gate B then folded and voted for a closure carrying an underpriced script
 * transaction that the network rejects.
 *
 * <p>Upstream (cardano-ledger {@code 9edd1c66}): {@code Dijkstra/Rules/Utxo.hs:373} runs {@code
 * Shelley.validateFeeTooSmallUTxO pp tx originalUtxo} on the <b>top</b> transaction; {@code
 * Dijkstra/Tx.hs:217} {@code getMinFeeTx = getConwayMinFeeTx}, i.e. {@code alonzoMinFeeTx} over
 * {@code totExUnits tx} — the top transaction's <em>own</em> redeemers. A sub-transaction carries
 * no fee, and {@code SubUtxo.hs} never runs the fee rule.
 *
 * <p>The fixture prices only the script term: {@code minFeeA = minFeeB = 0}, {@code priceMem = 1},
 * one redeemer declaring 1 000 000 memory units, fee 170 000. Without L-FEE-DJ the minimum is 0 and
 * the fee rule passes.
 */
final class Regression_lfee_dj_dijkstra_prices_script_term {

  private static final byte[] ADDRESS = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
  private static final long REDEEMER_MEM = 1_000_000L;
  private static final long FEE = 170_000L;

  /** Script term only: {@code minFee = mem * 1 + steps * 0}. */
  private static final ProtocolParams PP =
      new ProtocolParams(
          0,
          0,
          0,
          0,
          0,
          0,
          Ratio.ZERO,
          0,
          0,
          0,
          100_000_000L,
          100_000_000L,
          0,
          CostModels.EMPTY,
          Ratio.of(1, 1),
          Ratio.ZERO);

  // ---- (-) single-level: an underpriced script transaction is FeeTooSmall ----------------------

  @Test
  void singleLevelScriptTransactionIsPricedWithItsExecutionUnits() {
    byte[] in = filled(32, 0xA1);
    byte[] body = conwayShapedBody(in, 0, ADDRESS, 1_000_000 - FEE, FEE);
    byte[] tx = tx3(body, witnessSetWithRedeemer(bodyId(body), REDEEMER_MEM));

    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> validator(Map.of(new Transaction.Input(in, 0), 1_000_000L)).validate(decode(tx)));
    assertEquals(
        new ConwayApplyTxErr.FeeTooSmall(REDEEMER_MEM, FEE),
        rejected.structuredError().orElse(null),
        "the minimum must carry txscriptfee = 1 000 000 x priceMem; got: " + rejected.getMessage());
  }

  // ---- (-) sub-transaction path: the parent's redeemers are priced ----------------------------

  @Test
  void hierarchyParentScriptTransactionIsPricedWithItsExecutionUnits() {
    byte[] parentIn = filled(32, 0xA1);
    byte[] subIn = filled(32, 0xB2);
    byte[] subBody = subTransactionBody(subIn, 0, ADDRESS, 400_000);
    byte[] sub = tx3(subBody, vkeyWitnessSet(vkey(), bodyId(subBody)));
    byte[] body =
        bodyWithSubTransactions(parentIn, 0, ADDRESS, 1_000_000 - FEE, FEE, List.of(sub));
    byte[] tx = tx3(body, witnessSetWithRedeemer(bodyId(body), REDEEMER_MEM));

    Map<Transaction.Input, Long> utxo = new HashMap<>();
    utxo.put(new Transaction.Input(parentIn, 0), 1_000_000L);
    utxo.put(new Transaction.Input(subIn, 0), 400_000L);

    ValidationException rejected =
        assertThrows(ValidationException.class, () -> validator(utxo).validate(decode(tx)));
    assertEquals(
        new ConwayApplyTxErr.FeeTooSmall(REDEEMER_MEM, FEE),
        rejected.structuredError().orElse(null),
        "the parent's minimum must carry its own txscriptfee; got: " + rejected.getMessage());
  }

  // ---- (+) a fee that covers the script term clears the fee rule ------------------------------

  @Test
  void aFeeCoveringTheScriptTermIsNotFeeTooSmall() {
    // The redeemer has no script behind it, so a LATER rule may still refuse this transaction;
    // what is pinned is that the fee rule itself accepts a fee equal to the priced minimum.
    byte[] in = filled(32, 0xA1);
    byte[] body = conwayShapedBody(in, 0, ADDRESS, 2_000_000 - REDEEMER_MEM, REDEEMER_MEM);
    byte[] tx = tx3(body, witnessSetWithRedeemer(bodyId(body), REDEEMER_MEM));
    try {
      validator(Map.of(new Transaction.Input(in, 0), 2_000_000L)).validate(decode(tx));
    } catch (ValidationException later) {
      assertFalse(
          later.structuredError().orElse(null) instanceof ConwayApplyTxErr.FeeTooSmall,
          "a fee equal to the priced minimum must clear the fee rule: " + later.getMessage());
    }
  }

  // ---- (+) a transaction with no redeemers is unaffected --------------------------------------

  @Test
  void aTransactionWithoutRedeemersIsStillAccepted() {
    // The canonical magic-164 shape: vkey-witnessed, no scripts. Its txscriptfee is 0, so the
    // same parameters must accept it — the fix may not tighten the non-script case.
    byte[] in = filled(32, 0xA1);
    byte[] body = conwayShapedBody(in, 0, ADDRESS, 1_000_000 - FEE, FEE);
    byte[] tx = tx3(body, vkeyWitnessSet(vkey(), bodyId(body)));
    assertDoesNotThrow(
        () -> validator(Map.of(new Transaction.Input(in, 0), 1_000_000L)).validate(decode(tx)));
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static DijkstraLedgerValidator validator(Map<Transaction.Input, Long> coins) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    coins.forEach((in, coin) -> utxo.put(in, new UtxoEntry(coin, payCred(), MultiAsset.EMPTY)));
    return new DijkstraLedgerValidator(viewOf(utxo), PP);
  }

  private static DijkstraTx.DecodedTransaction decode(byte[] tx) {
    return DijkstraTx.decodeTransaction(tx);
  }

  /**
   * {@code {0: [[vkey, sig]], 5: {[0 (spend), 0] => [0 (data), [mem, 0]]}}} — one vkey witness
   * over {@code bodyId} and one spend redeemer declaring {@code mem} memory units. Key 5 is the
   * Conway map, not the legacy list.
   */
  private static byte[] witnessSetWithRedeemer(byte[] bodyId, long mem) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey())
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .writeUInt(5)
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(mem)
        .writeUInt(0)
        .toByteArray();
  }
}
