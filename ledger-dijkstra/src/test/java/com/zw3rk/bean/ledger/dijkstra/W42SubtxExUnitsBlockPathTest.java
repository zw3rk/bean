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
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.payCred;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.subTransactionBody;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.tx3;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.viewOf;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.vkey;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * W42-5-R1 (D2). A followed block prices the top's redeemers. A W42 total that would fail the fee
 * or {@code ExUnitsTooBigUTxO} is counted as {@code LEIOS_SUBTX_EXUNITS} unless {@code
 * cardano.bean.leiosSubtxExunits.blockEnforce=true}. Admission refuses the total either way.
 */
final class W42SubtxExUnitsBlockPathTest {

  private static final byte[] ADDRESS = enterprise();
  private static final byte[] COLLATERAL_IN = filled(32, 0xC3);
  private static final long TOP_MEM = 1_000_000L;
  private static final long SUB_MEM = 500_000L;
  private static final long TOTAL_MEM = TOP_MEM + SUB_MEM;
  private static final long SUB_COIN = 400_000L;
  private static final WitnessSet.PlutusScript SCRIPT =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V3, HexFormat.of().parseHex("450101002499"));

  /** Script term only: {@code minFee = mem * 1}. The ex-units cap is far above the fixture. */
  private static final ProtocolParams FEE_PARAMS = params(100_000_000L);

  /** The cap sits between the top's units and the batch total. The fee covers the batch. */
  private static final ProtocolParams EX_UNITS_PARAMS = params(1_200_000L);

  @Test
  void blockPathAcceptsAFeeThatCoversOnlyTheTopAndCountsTheTotal() {
    Hierarchy hierarchy = hierarchy(2_000_000L, 1_000_000L);
    DijkstraLedgerValidator followed = validator(hierarchy, FEE_PARAMS);
    followed.setBlockPath(true);
    assertDoesNotThrow(() -> followed.validate(decode(hierarchy.tx, LeiosPrototype.W42)));
    assertEquals(1, followed.subtxExUnitsDivergences());
  }

  @Test
  void blockPathRefusesThatFeeWhenTheRuleIsEnforced() {
    Hierarchy hierarchy = hierarchy(2_000_000L, 1_000_000L);
    DijkstraLedgerValidator followed = validator(hierarchy, FEE_PARAMS);
    followed.setBlockPath(true);
    followed.setSubtxExUnitsEnforce(true);
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> followed.validate(decode(hierarchy.tx, LeiosPrototype.W42)));
    assertEquals(
        new ConwayApplyTxErr.FeeTooSmall(TOTAL_MEM, 1_000_000L),
        rejected.structuredError().orElse(null),
        rejected.getMessage());
    assertEquals(0, followed.subtxExUnitsDivergences());
  }

  @Test
  void admissionRefusesThatFeeWhetherOrNotTheRuleIsEnforced() {
    Hierarchy hierarchy = hierarchy(2_000_000L, 1_000_000L);
    ValidationException off =
        assertThrows(
            ValidationException.class,
            () ->
                validator(hierarchy, FEE_PARAMS)
                    .validate(decode(hierarchy.tx, LeiosPrototype.W42)));
    assertEquals(
        new ConwayApplyTxErr.FeeTooSmall(TOTAL_MEM, 1_000_000L),
        off.structuredError().orElse(null),
        off.getMessage());

    DijkstraLedgerValidator on = validator(hierarchy, FEE_PARAMS);
    on.setSubtxExUnitsEnforce(true);
    ValidationException enforced =
        assertThrows(
            ValidationException.class, () -> on.validate(decode(hierarchy.tx, LeiosPrototype.W42)));
    assertEquals(
        new ConwayApplyTxErr.FeeTooSmall(TOTAL_MEM, 1_000_000L),
        enforced.structuredError().orElse(null),
        enforced.getMessage());
    assertEquals(0, on.subtxExUnitsDivergences());
  }

  @Test
  void blockPathAcceptsUnitsThatFitOnlyTheTopAndCountsTheTotal() {
    Hierarchy hierarchy = hierarchy(12_000_000L, 10_000_000L);
    DijkstraLedgerValidator followed = validator(hierarchy, EX_UNITS_PARAMS);
    followed.setBlockPath(true);
    assertDoesNotThrow(() -> followed.validate(decode(hierarchy.tx, LeiosPrototype.W42)));
    assertEquals(1, followed.subtxExUnitsDivergences());

    ValidationException admitted =
        assertThrows(
            ValidationException.class,
            () ->
                validator(hierarchy, EX_UNITS_PARAMS)
                    .validate(decode(hierarchy.tx, LeiosPrototype.W42)));
    assertTrue(admitted.getMessage().contains("ExUnitsTooBigUTxO"), admitted.getMessage());
    assertTrue(admitted.getMessage().contains("1500000"), admitted.getMessage());
  }

  @Test
  void blockPathBelowW42DoesNotCount() {
    Hierarchy hierarchy = hierarchy(2_000_000L, 1_000_000L);
    DijkstraLedgerValidator followed = validator(hierarchy, FEE_PARAMS);
    followed.setBlockPath(true);
    assertDoesNotThrow(() -> followed.validate(decode(hierarchy.tx, LeiosPrototype.NONE)));
    assertEquals(0, followed.subtxExUnitsDivergences());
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

  private static byte[] enterprise() {
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11);
    address[0] = 0x60;
    return address;
  }

  /** Parent input coin {@code parentInCoin}, output {@code parentInCoin - fee}, fee {@code fee}. */
  private static Hierarchy hierarchy(long parentInCoin, long fee) {
    byte[] parentIn = filled(32, 0xA1);
    byte[] subIn = filled(32, 0xB2);
    byte[] subBody = subTransactionBody(subIn, 0, ADDRESS, SUB_COIN);
    byte[] sub = tx3(subBody, scriptWitness(bodyId(subBody), SUB_MEM));
    byte[] body = parentBody(parentIn, parentInCoin - fee, fee, sub);
    byte[] tx = tx3(body, scriptWitness(bodyId(body), TOP_MEM));
    return new Hierarchy(parentIn, subIn, tx, parentInCoin);
  }

  private static byte[] parentBody(byte[] parentIn, long coin, long fee, byte[] sub) {
    return new CborWriter()
        .writeMapHeader(5)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(parentIn)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(ADDRESS)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(fee)
        .writeUInt(13)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(COLLATERAL_IN)
        .writeUInt(0)
        .writeUInt(23)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeEncoded(sub)
        .toByteArray();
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
        new UtxoEntry(SUB_COIN, script, MultiAsset.EMPTY));
    utxo.put(
        new Transaction.Input(COLLATERAL_IN, 0),
        new UtxoEntry(2_000_000L, payCred(), MultiAsset.EMPTY));
    return new DijkstraLedgerValidator(viewOf(utxo), params);
  }

  private static DijkstraTx.DecodedTransaction decode(byte[] tx, LeiosPrototype generation) {
    return DijkstraTx.decodeTransaction(tx, generation);
  }

  private record Hierarchy(byte[] parentIn, byte[] subIn, byte[] tx, long parentCoin) {}
}
