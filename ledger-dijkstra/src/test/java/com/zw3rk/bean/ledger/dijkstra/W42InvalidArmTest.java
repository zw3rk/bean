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
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * W42-6. Under W42 the invalid arm checks the declared treasury at every level and the batch
 * non-distinct reference-script size ({@code 9df9f98c} {@code Dijkstra/Rules/Ledger.hs:315-330},
 * {@code Dijkstra/UTxO.hs:262-275}). Below W42 DJINVALID-1 is kept. The block path counts {@code
 * LEIOS_INVALID_ARM} until {@code cardano.bean.leiosInvalidArm.blockEnforce=true}.
 */
final class W42InvalidArmTest {

  private static final byte[] ADDRESS = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
  private static final byte[] PARENT_IN = filled(32, 0xA1);
  private static final byte[] SUB_IN = filled(32, 0xB2);
  private static final ProtocolParams CONWAY_SHAPED = new ProtocolParams(0, 0);
  private static final long DECLARED_TREASURY = 999L;
  private static final long ACTUAL_TREASURY = 1_000L;
  private static final long CONWAY_REF_SCRIPT_CAP = 204_800L;

  @Test
  void wrongDeclaredTreasuryOnTheInvalidArmIsRefusedUnderW42() {
    ValidationException single =
        assertThrows(
            ValidationException.class,
            () -> treasuryValidator().validate(singleTreasury(LeiosPrototype.W42), -1L, false));
    assertEquals(
        new ConwayApplyTxErr.TreasuryValueMismatch(ACTUAL_TREASURY, DECLARED_TREASURY),
        single.structuredError().orElse(null),
        single.getMessage());

    // The parent declares no treasury. The mismatch is on the sub level, which W42 checks even
    // though the top transaction is phase-2 invalid.
    ValidationException hierarchy =
        assertThrows(
            ValidationException.class,
            () -> treasuryValidator().validate(hierarchyTreasury(LeiosPrototype.W42), -1L, false));
    assertEquals(
        new ConwayApplyTxErr.TreasuryValueMismatch(ACTUAL_TREASURY, DECLARED_TREASURY),
        hierarchy.structuredError().orElse(null),
        hierarchy.getMessage());
  }

  @Test
  void oversizeReferenceScriptBatchOnTheInvalidArmIsRefusedUnderW42() {
    // 150_000 + 150_000 = 300_000 > 204_800. Each level alone is under the cap.
    ValidationException batch =
        assertThrows(
            ValidationException.class,
            () ->
                refValidator(150_000, 150_000)
                    .validate(hierarchyRefs(LeiosPrototype.W42), -1L, false));
    assertEquals(
        new ConwayApplyTxErr.RefScriptsSizeTooBig(300_000, CONWAY_REF_SCRIPT_CAP),
        batch.structuredError().orElse(null),
        batch.getMessage());

    ValidationException single =
        assertThrows(
            ValidationException.class,
            () ->
                refValidator(300_000, 0).validate(singleOversize(LeiosPrototype.W42), -1L, false));
    assertEquals(
        new ConwayApplyTxErr.RefScriptsSizeTooBig(300_000, CONWAY_REF_SCRIPT_CAP),
        single.structuredError().orElse(null),
        single.getMessage());
  }

  @Test
  void belowW42KeepsTheDjinvalidOutcomeOnTheInvalidArm() {
    assertDoesNotThrow(
        () -> treasuryValidator().validate(singleTreasury(LeiosPrototype.NONE), -1L, false));
    assertDoesNotThrow(
        () -> treasuryValidator().validate(hierarchyTreasury(LeiosPrototype.NONE), -1L, false));
    assertDoesNotThrow(
        () ->
            refValidator(150_000, 150_000)
                .validate(hierarchyRefs(LeiosPrototype.NONE), -1L, false));
    assertDoesNotThrow(
        () -> refValidator(300_000, 0).validate(singleOversize(LeiosPrototype.NONE), -1L, false));
  }

  @Test
  void blockPathCountsTheInvalidArmUntilEnforced() {
    DijkstraLedgerValidator counting = treasuryValidator();
    counting.monitorInvalidArm();
    assertDoesNotThrow(() -> counting.validate(singleTreasury(LeiosPrototype.W42), -1L, false));
    assertEquals(1, counting.invalidArmDivergences());

    DijkstraLedgerValidator enforcing = treasuryValidator();
    enforcing.monitorInvalidArm();
    enforcing.setInvalidArmEnforce(true);
    assertThrows(
        ValidationException.class,
        () -> enforcing.validate(singleTreasury(LeiosPrototype.W42), -1L, false));

    DijkstraLedgerValidator preW42 = treasuryValidator();
    preW42.monitorInvalidArm();
    assertDoesNotThrow(() -> preW42.validate(singleTreasury(LeiosPrototype.NONE), -1L, false));
    assertEquals(0, preW42.invalidArmDivergences());

    // The valid arm stays a hard refusal and is not charged to the invalid-arm counter.
    DijkstraLedgerValidator validArm = refValidator(150_000, 150_000);
    validArm.monitorInvalidArm();
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validArm.validate(hierarchyRefs(LeiosPrototype.W42), -1L, true));
    assertEquals(
        new ConwayApplyTxErr.RefScriptsSizeTooBig(300_000, CONWAY_REF_SCRIPT_CAP),
        refused.structuredError().orElse(null),
        refused.getMessage());
    assertEquals(0, validArm.invalidArmDivergences());
  }

  private static DijkstraLedgerValidator treasuryValidator() {
    DijkstraLedgerValidator validator = new DijkstraLedgerValidator(viewOf(coins()), CONWAY_SHAPED);
    validator.setTreasury(epoch -> OptionalLong.of(ACTUAL_TREASURY));
    return validator;
  }

  private static DijkstraLedgerValidator refValidator(int parentScripts, int subScripts) {
    Map<Transaction.Input, UtxoEntry> utxo = coins();
    utxo.put(
        new Transaction.Input(PARENT_IN, 0),
        new UtxoEntry(1_000_000, payCred(), MultiAsset.EMPTY, parentScripts));
    utxo.put(
        new Transaction.Input(SUB_IN, 0),
        new UtxoEntry(400_000, payCred(), MultiAsset.EMPTY, subScripts));
    return new DijkstraLedgerValidator(viewOf(utxo), CONWAY_SHAPED);
  }

  /** Parent input 1_000_000, sub input 400_000, no reference scripts. */
  private static Map<Transaction.Input, UtxoEntry> coins() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(PARENT_IN, 0),
        new UtxoEntry(1_000_000, payCred(), MultiAsset.EMPTY, 0));
    utxo.put(
        new Transaction.Input(SUB_IN, 0), new UtxoEntry(400_000, payCred(), MultiAsset.EMPTY, 0));
    return utxo;
  }

  private static DijkstraTx.DecodedTransaction singleTreasury(LeiosPrototype prototype) {
    byte[] body = bodyWithTreasury(PARENT_IN, 700_000, 300_000, DECLARED_TREASURY);
    return decode(tx3(body, vkeyWitnessSet(vkey(), bodyId(body))), prototype);
  }

  /** Parent declares no treasury. The sub level declares {@link #DECLARED_TREASURY}. */
  private static DijkstraTx.DecodedTransaction hierarchyTreasury(LeiosPrototype prototype) {
    byte[] subBody = subBodyWithTreasury(SUB_IN, 400_000, DECLARED_TREASURY);
    byte[] sub = tx3(subBody, vkeyWitnessSet(vkey(), bodyId(subBody)));
    byte[] body = bodyWithSubTransactions(PARENT_IN, 0, ADDRESS, 700_000, 300_000, List.of(sub));
    return decode(tx3(body, vkeyWitnessSet(vkey(), bodyId(body))), prototype);
  }

  private static DijkstraTx.DecodedTransaction hierarchyRefs(LeiosPrototype prototype) {
    byte[] subBody = subTransactionBody(SUB_IN, 0, ADDRESS, 400_000);
    byte[] sub = tx3(subBody, vkeyWitnessSet(vkey(), bodyId(subBody)));
    byte[] body = bodyWithSubTransactions(PARENT_IN, 0, ADDRESS, 700_000, 300_000, List.of(sub));
    return decode(tx3(body, vkeyWitnessSet(vkey(), bodyId(body))), prototype);
  }

  private static DijkstraTx.DecodedTransaction singleOversize(LeiosPrototype prototype) {
    byte[] body = conwayShapedBody(PARENT_IN, 0, ADDRESS, 700_000, 300_000);
    return decode(tx3(body, vkeyWitnessSet(vkey(), bodyId(body))), prototype);
  }

  private static DijkstraTx.DecodedTransaction decode(byte[] tx, LeiosPrototype prototype) {
    return DijkstraTx.decodeTransaction(tx, prototype);
  }

  /** Conway-shaped body plus key 21 {@code current_treasury_value}. */
  private static byte[] bodyWithTreasury(byte[] inputTxId, long coin, long fee, long treasury) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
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
        .writeUInt(21)
        .writeUInt(treasury)
        .toByteArray();
  }

  /** Sub-transaction body plus key 21. A sub body carries no fee. */
  private static byte[] subBodyWithTreasury(byte[] inputTxId, long coin, long treasury) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(ADDRESS)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(21)
        .writeUInt(treasury)
        .toByteArray();
  }
}
