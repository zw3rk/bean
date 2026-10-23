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
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.subTransactionBody;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.tx3;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.viewOf;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.vkey;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * W42-5: {@code getTotalExUnits} is the top's redeemers below W42 and the top plus every
 * sub-transaction at W42. The minimum fee and {@code ExUnitsTooBigUTxO} both read that sum. The fee
 * still runs first.
 */
final class W42TotalExUnitsTest {

  private static final byte[] ADDRESS = filled(29, 0x00);
  private static final long TOP_MEM = 1_000_000L;
  private static final long SUB_MEM = 500_000L;
  private static final long TOTAL_MEM = TOP_MEM + SUB_MEM;
  private static final WitnessSet.PlutusScript SCRIPT =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V3, HexFormat.of().parseHex("450101002499"));

  /** Script term only: {@code minFee = mem * 1}. The ex-units cap is far above the fixture. */
  private static final ProtocolParams FEE_PARAMS = params(100_000_000L);

  /** The cap sits between the top's units and the batch total. The fee covers the batch. */
  private static final ProtocolParams EX_UNITS_PARAMS = params(1_200_000L);

  @Test
  void totalSumsSubTransactionRedeemersOnlyAtW42() {
    WitnessSet top = witness(3L);
    WitnessSet sub = witness(5L);
    assertEquals(3L, mem(DijkstraExUnits.total(LeiosPrototype.W36, top, List.of(sub))));
    assertEquals(8L, mem(DijkstraExUnits.total(LeiosPrototype.W42, top, List.of(sub))));
    assertEquals(3L, mem(DijkstraExUnits.total(LeiosPrototype.NONE, top, List.of(sub))));
  }

  @Test
  void theArmedProjectionReportsSubTransactionRedeemersAtW42() {
    byte[] body = hierarchy(1_000_000L, 1_000_000L).body;
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.of(LeiosPrototype.W42));
    try {
      List<WitnessSet.Redeemer> subs = TxLevelProjection.active().subTransactionRedeemers(body);
      assertEquals(1, subs.size());
      assertEquals(SUB_MEM, subs.getFirst().exUnitsMem());
    } finally {
      TxLevelProjection.resetForTesting();
    }
    assertTrue(DijkstraTxLevels.of(LeiosPrototype.W36).subTransactionRedeemers(body).isEmpty());
  }

  @Test
  void decodedTotalFollowsTheGeneration() {
    Hierarchy hierarchy = hierarchy(2_000_000L, 1_000_000L);
    assertEquals(TOP_MEM, mem(DijkstraExUnits.total(decode(hierarchy.tx, LeiosPrototype.W36))));
    assertEquals(TOTAL_MEM, mem(DijkstraExUnits.total(decode(hierarchy.tx, LeiosPrototype.W42))));
  }

  @Test
  void w42PricesTheBatchAndW36PricesTheTop() {
    Hierarchy hierarchy = hierarchy(2_000_000L, 1_000_000L);
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () ->
                validator(hierarchy, FEE_PARAMS)
                    .validate(decode(hierarchy.tx, LeiosPrototype.W42)));
    assertEquals(
        new ConwayApplyTxErr.FeeTooSmall(TOTAL_MEM, 1_000_000L),
        rejected.structuredError().orElse(null),
        rejected.getMessage());

    try {
      validator(hierarchy, FEE_PARAMS).validate(decode(hierarchy.tx, LeiosPrototype.W36));
    } catch (ValidationException later) {
      assertFalse(
          later.structuredError().orElse(null) instanceof ConwayApplyTxErr.FeeTooSmall,
          later.getMessage());
    }
  }

  @Test
  void w42CapsTheBatchAndW36CapsTheTop() {
    Hierarchy hierarchy = hierarchy(12_000_000L, 10_000_000L);
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () ->
                validator(hierarchy, EX_UNITS_PARAMS)
                    .validate(decode(hierarchy.tx, LeiosPrototype.W42)));
    assertTrue(rejected.getMessage().contains("ExUnitsTooBigUTxO"), rejected.getMessage());
    assertTrue(rejected.getMessage().contains("1500000"), rejected.getMessage());

    try {
      validator(hierarchy, EX_UNITS_PARAMS).validate(decode(hierarchy.tx, LeiosPrototype.W36));
    } catch (ValidationException later) {
      assertFalse(later.getMessage().contains("ExUnitsTooBigUTxO"), later.getMessage());
    }
  }

  private static ProtocolParams params(long maxTxExUnitsMem) {
    return new ProtocolParams(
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
        maxTxExUnitsMem,
        100_000_000L,
        0,
        CostModels.EMPTY,
        Ratio.of(1, 1),
        Ratio.ZERO);
  }

  private static WitnessSet witness(long mem) {
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(
            new WitnessSet.Redeemer(
                WitnessSet.Redeemer.Tag.SPEND, 0, new byte[0], new byte[] {0x00}, mem, 0L)));
  }

  private static long mem(List<WitnessSet.Redeemer> redeemers) {
    long mem = 0;
    for (WitnessSet.Redeemer redeemer : redeemers) {
      mem += redeemer.exUnitsMem();
    }
    return mem;
  }

  /** Parent input {@code parentIn}, output {@code parentIn - fee}, fee {@code fee}. */
  private static Hierarchy hierarchy(long parentInCoin, long fee) {
    byte[] parentIn = filled(32, 0xA1);
    byte[] subIn = filled(32, 0xB2);
    byte[] subBody = subTransactionBody(subIn, 0, ADDRESS, 400_000L);
    byte[] sub = tx3(subBody, scriptWitness(bodyId(subBody), SUB_MEM));
    byte[] body =
        bodyWithSubTransactions(parentIn, 0, ADDRESS, parentInCoin - fee, fee, List.of(sub));
    byte[] tx = tx3(body, scriptWitness(bodyId(body), TOP_MEM));
    return new Hierarchy(parentIn, subIn, body, tx, parentInCoin);
  }

  private static byte[] scriptWitness(byte[] bodyHash, long mem) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey())
        .writeBytes(Ed25519.sign(SEED, bodyHash))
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
        .writeUInt(7)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeBytes(SCRIPT.cbor())
        .toByteArray();
  }

  private static DijkstraLedgerValidator validator(Hierarchy hierarchy, ProtocolParams params) {
    Credential script = Credential.scriptHash(SCRIPT.scriptHash());
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(hierarchy.parentIn, 0),
        new UtxoEntry(hierarchy.parentCoin, script, MultiAsset.EMPTY));
    utxo.put(
        new Transaction.Input(hierarchy.subIn, 0),
        new UtxoEntry(400_000L, script, MultiAsset.EMPTY));
    return new DijkstraLedgerValidator(viewOf(utxo), params);
  }

  private static DijkstraTx.DecodedTransaction decode(byte[] tx, LeiosPrototype generation) {
    return DijkstraTx.decodeTransaction(tx, generation);
  }

  private record Hierarchy(
      byte[] parentIn, byte[] subIn, byte[] body, byte[] tx, long parentCoin) {}
}
