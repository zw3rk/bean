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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * RUL-81 — in Dijkstra the per-transaction reference-script cap is the governance-updatable
 * protocol parameter {@code maxRefScriptSizePerTx} (update key 35), not Conway's hardcoded 204 800.
 *
 * <p>Upstream (cardano-ledger {@code 9edd1c66}): Conway's {@code ppMaxRefScriptSizePerTxG} is
 * {@code L.to . const $ 200 * 1024} ({@code Conway/PParams.hs:980}); Dijkstra's reads the field
 * {@code dppMaxRefScriptSizePerTx} ({@code Dijkstra/PParams.hs:584}), which the Dijkstra genesis
 * sets and governance can change. The served PParams array is positional over {@code eraPParams}
 * ({@code Core/PParams.hs:198-203}), so in a Dijkstra array the field sits at index 32 — after the
 * 31 Conway fields and {@code maxRefScriptSizePerBlock} (31) — which is also where {@code
 * Enact.arrayIndexForUpdateKey(35)} writes an enacted change.
 *
 * <p>The hazard is a false reject on the live magic-164 producer: a governance raise above 204 800
 * would leave bean refusing transactions the network accepts. The Conway bound must not move.
 */
final class Regression_rul81_governed_ref_script_cap {

  private static final long CONWAY_CAP = 204_800L;
  private static final long RAISED = 409_600L;
  private static final byte[] TXID = filled(32, 0x7E);

  // ---- (+) a governance raise relaxes the bound -------------------------------------------------

  @Test
  void aDijkstraArrayCarryingARaisedCapAcceptsAboveTheConwayConstant() {
    ProtocolParams pp = SnapshotLoader.protocolParamsFromArray(dijkstraArray(RAISED));
    Transaction tx = txSpending(input(0xA0));
    assertDoesNotThrow(
        () -> validator(pp, 300_000).requireTransactionCaps(tx, noWitnesses()),
        "300 000 bytes is within the governed 409 600 and must not be refused");
    assertDoesNotThrow(
        () -> validator(pp, (int) RAISED).requireTransactionCaps(tx, noWitnesses()),
        "the governed bound is inclusive");
  }

  // ---- (-) the governed bound still binds -------------------------------------------------------

  @Test
  void oneByteOverTheGovernedCapIsRejectedWithTheGovernedMaximum() {
    ProtocolParams pp = SnapshotLoader.protocolParamsFromArray(dijkstraArray(RAISED));
    Transaction tx = txSpending(input(0xA0));
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> validator(pp, (int) RAISED + 1).requireTransactionCaps(tx, noWitnesses()));
    assertEquals(
        new ConwayApplyTxErr.RefScriptsSizeTooBig(RAISED + 1, RAISED),
        rejected.structuredError().orElseThrow());
  }

  @Test
  void aDijkstraArrayCarryingALoweredCapBindsAtTheLoweredValue() {
    // Never looser than the network either: a governance DECREASE binds too.
    ProtocolParams pp = SnapshotLoader.protocolParamsFromArray(dijkstraArray(100_000));
    Transaction tx = txSpending(input(0xA0));
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> validator(pp, 100_001).requireTransactionCaps(tx, noWitnesses()));
    assertEquals(
        new ConwayApplyTxErr.RefScriptsSizeTooBig(100_001, 100_000),
        rejected.structuredError().orElseThrow());
  }

  // ---- (+/-) Conway keeps its hardcoded constant ------------------------------------------------

  @Test
  void aConwayArrayKeepsTheHardcodedConstant() {
    ProtocolParams pp = SnapshotLoader.protocolParamsFromArray(conwayArray());
    Transaction tx = txSpending(input(0xA0));
    assertDoesNotThrow(
        () -> validator(pp, (int) CONWAY_CAP).requireTransactionCaps(tx, noWitnesses()));
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> validator(pp, (int) CONWAY_CAP + 1).requireTransactionCaps(tx, noWitnesses()));
    assertEquals(
        new ConwayApplyTxErr.RefScriptsSizeTooBig(CONWAY_CAP + 1, CONWAY_CAP),
        rejected.structuredError().orElseThrow());
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static LedgerValidator validator(ProtocolParams pp, int refScriptSize) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input(0xA0), new UtxoEntry(2_000_000L, null, MultiAsset.EMPTY, refScriptSize));
    return new LedgerValidator(utxo, pp, 0);
  }

  /** The 31 Conway positional fields (0..30). Only the structured ones are encoded faithfully. */
  private static CborWriter conwayFields(CborWriter w) {
    w.writeUInt(0); // 0  minFeeA
    w.writeUInt(0); // 1  minFeeB
    w.writeUInt(90_112); // 2  maxBlockBodySize
    w.writeUInt(0); // 3  maxTxSize (0 = unchecked)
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
    w.writeUInt(0); // 14 coinsPerUTxOByte (0 = min-UTxO unchecked)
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
  private static byte[] dijkstraArray(long maxRefScriptSizePerTx) {
    CborWriter w = conwayFields(new CborWriter().writeArrayHeader(35));
    w.writeUInt(1_048_576); // 31 maxRefScriptSizePerBlock (key 34)
    w.writeUInt(maxRefScriptSizePerTx); // 32 maxRefScriptSizePerTx (key 35)
    w.writeUInt(25_600); // 33 refScriptCostStride (key 36)
    rational(w, 6, 5); // 34 refScriptCostMultiplier (key 37)
    return w.toByteArray();
  }

  private static void rational(CborWriter w, long num, long den) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(num).writeUInt(den);
  }

  private static WitnessSet noWitnesses() {
    return new WitnessSet(List.of());
  }

  private static Transaction txSpending(Transaction.Input input) {
    return new Transaction(
        TXID,
        List.of(input),
        List.of(),
        0L,
        0L,
        0L,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1L,
        List.of(),
        List.of(),
        List.of(),
        false);
  }

  private static Transaction.Input input(int fill) {
    return new Transaction.Input(filled(32, fill), 0);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
