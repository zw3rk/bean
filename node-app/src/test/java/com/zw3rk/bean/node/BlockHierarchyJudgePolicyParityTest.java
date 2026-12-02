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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

/** The production block path must carry its policy and epoch context into every hierarchy. */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
final class BlockHierarchyJudgePolicyParityTest {
  private static final byte[] SEED = DijkstraSubTxWire.filled(32, 0x51);
  private static final byte[] PARENT_IN = DijkstraSubTxWire.filled(32, 0xA1);
  private static final byte[] SUB_IN = DijkstraSubTxWire.filled(32, 0xB2);
  private static final long SLOT = 4_242L;
  private String oldIntegrity;
  private String oldTreasury;

  @BeforeEach
  void arm() {
    oldIntegrity = System.getProperty(LedgerValidator.SCRIPT_INTEGRITY_BLOCK_ENFORCE);
    oldTreasury = System.getProperty(MonitoredRule.TREASURY_VALUE.property());
    System.clearProperty(LedgerValidator.SCRIPT_INTEGRITY_BLOCK_ENFORCE);
    System.setProperty(MonitoredRule.TREASURY_VALUE.property(), "true");
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.INSTANCE);
  }

  @AfterEach
  void restore() {
    restoreProperty(LedgerValidator.SCRIPT_INTEGRITY_BLOCK_ENFORCE, oldIntegrity);
    restoreProperty(MonitoredRule.TREASURY_VALUE.property(), oldTreasury);
    TxLevelProjection.resetForTesting();
    LeiosPrototype.resetForTesting();
  }

  @Test
  void scriptDataHashIsEnforcedAtBothLevelsByDefault() {
    for (boolean sub : List.of(false, true)) {
      List<String> failures = validator().divergences(SLOT, block(sub, !sub, null));
      assertEquals(1, failures.size(), failures.toString());
      assertTrue(failures.getFirst().contains("script_data_hash"), failures.toString());
    }
  }

  @Test
  void explicitIntegrityKillSwitchAppliesToBothLevels() {
    System.setProperty(LedgerValidator.SCRIPT_INTEGRITY_BLOCK_ENFORCE, "false");
    assertEquals(List.of(), validator().divergences(SLOT, block(true, true, null)));
    System.setProperty(LedgerValidator.SCRIPT_INTEGRITY_BLOCK_ENFORCE, "true");
    assertTrue(
        validator().divergences(SLOT, block(true, true, null)).stream()
            .anyMatch(message -> message.contains("script_data_hash")));
  }

  @Test
  void treasuryUsesTheBlocksEpochAndRejectsAMismatchingDeclaration() {
    AtomicLong asked = new AtomicLong(-1);
    BlockValidator validator = validator();
    validator.setTreasury(
        epoch -> {
          asked.set(epoch);
          return epoch == 42 ? OptionalLong.of(123) : OptionalLong.empty();
        });
    List<String> failures = validator.divergences(SLOT, block(false, false, 124L));
    assertEquals(42, asked.get());
    assertEquals(1, failures.size(), failures.toString());
    assertTrue(failures.getFirst().contains("ConwayTreasuryValueMismatch"), failures.toString());
  }

  @Test
  void matchingAndUnknownEpochTreasuryRemainAccepted() {
    BlockValidator matching = validator();
    matching.setTreasury(epoch -> epoch == 42 ? OptionalLong.of(123) : OptionalLong.empty());
    assertEquals(List.of(), matching.divergences(SLOT, block(false, false, 123L)));
    BlockValidator unknown = validator();
    unknown.setTreasury(epoch -> epoch == 41 ? OptionalLong.of(123) : OptionalLong.empty());
    assertEquals(List.of(), unknown.divergences(SLOT, block(false, false, 124L)));
  }

  private static BlockValidator validator() {
    Credential payment = Credential.keyHash(Blake2b.hash224(Ed25519.derivePublicKey(SEED)));
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    view.put(new Transaction.Input(PARENT_IN, 0), new UtxoEntry(100, payment, MultiAsset.EMPTY));
    view.put(new Transaction.Input(SUB_IN, 0), new UtxoEntry(100, payment, MultiAsset.EMPTY));
    BlockValidator validator = new BlockValidator(view, new ProtocolParams(0, 0), -1, false);
    validator.setLeiosPrototype(LeiosPrototype.W42);
    validator.setEpochOfSlot(slot -> slot / 100);
    return validator;
  }

  private static ConwayBlockBody block(boolean badSubHash, boolean badTopHash, Long treasury) {
    Map<Integer, byte[]> subFields = fields(SUB_IN);
    if (badSubHash) {
      subFields.put(11, new CborWriter().writeBytes(new byte[32]).toByteArray());
    }
    byte[] sub = signed(DijkstraSubTxWire.body(subFields));
    Map<Integer, byte[]> topFields = fields(PARENT_IN);
    topFields.put(2, new CborWriter().writeUInt(0).toByteArray());
    if (badTopHash) {
      topFields.put(11, new CborWriter().writeBytes(new byte[32]).toByteArray());
    }
    if (treasury != null) {
      topFields.put(21, new CborWriter().writeUInt(treasury).toByteArray());
    }
    topFields.put(23, DijkstraSubTxWire.subTransactionSet(List.of(sub)));
    byte[] tx = signed(DijkstraSubTxWire.body(topFields));
    byte[] raw =
        new CborWriter()
            .writeArrayHeader(4)
            .writeNull()
            .writeArrayHeader(1)
            .writeEncoded(tx)
            .writeNull()
            .writeNull()
            .toByteArray();
    return ConwayBlockBody.decodeNonSegregated(raw, 12, DijkstraTxLevels.INSTANCE);
  }

  private static Map<Integer, byte[]> fields(byte[] input) {
    Map<Integer, byte[]> fields = new HashMap<>();
    fields.put(0, DijkstraSubTxWire.inputSet(input, 0));
    fields.put(
        1,
        DijkstraSubTxWire.outputs(
            DijkstraSubTxWire.txOut(DijkstraSubTxWire.enterpriseAddress(), 100)));
    return fields;
  }

  private static byte[] signed(byte[] body) {
    byte[] witnesses =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(Ed25519.derivePublicKey(SEED))
            .writeBytes(Ed25519.sign(SEED, Blake2b.hash256(body)))
            .toByteArray();
    return DijkstraSubTxWire.tx3(body, witnesses);
  }

  private static void restoreProperty(String name, String value) {
    if (value == null) {
      System.clearProperty(name);
    } else {
      System.setProperty(name, value);
    }
  }
}
