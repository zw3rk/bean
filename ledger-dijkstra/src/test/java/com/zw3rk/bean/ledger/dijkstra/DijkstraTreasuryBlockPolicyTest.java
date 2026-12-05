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
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.DijkstraTestWire.payCred;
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
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

/** R2-S3-5: treasury monitoring is independent of the Dijkstra hierarchy and validity arm. */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
final class DijkstraTreasuryBlockPolicyTest {
  private static final byte[] ADDRESS = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
  private static final byte[] PARENT_IN = filled(32, 0xA1);
  private static final byte[] SUB_IN = filled(32, 0xB2);

  @Test
  void blockKillSwitchCountsTreasuryMismatchAtEitherLevelAndOnEitherArm() {
    withTreasuryEnforcement(
        false,
        () -> {
          for (boolean hierarchy : new boolean[] {false, true}) {
            for (boolean phase2Valid : new boolean[] {false, true}) {
              DijkstraLedgerValidator validator = validator(true);
              assertDoesNotThrow(
                  () -> validator.validate(transaction(hierarchy), -1L, phase2Valid));
              assertEquals(1, validator.monitoredJudged(MonitoredRule.TREASURY_VALUE));
              assertEquals(1, validator.monitoredDivergenceCount(MonitoredRule.TREASURY_VALUE));
              assertEquals(0, validator.invalidArmDivergences());
            }
          }
        });
  }

  @Test
  void blockEnforcementRejectsEvenWhenInvalidArmMonitoringIsEnabled() {
    withTreasuryEnforcement(true, () -> assertRejected(true));
  }

  @Test
  void admissionStillRejectsWithTheBlockKillSwitchOff() {
    withTreasuryEnforcement(false, () -> assertRejected(false));
  }

  private static void assertRejected(boolean blockPath) {
    for (boolean hierarchy : new boolean[] {false, true}) {
      for (boolean phase2Valid : new boolean[] {false, true}) {
        DijkstraLedgerValidator validator = validator(blockPath);
        ValidationException error =
            assertThrows(
                ValidationException.class,
                () -> validator.validate(transaction(hierarchy), -1L, phase2Valid));
        assertEquals(
            new ConwayApplyTxErr.TreasuryValueMismatch(1_000L, 999L),
            error.structuredError().orElse(null));
      }
    }
  }

  private static DijkstraLedgerValidator validator(boolean blockPath) {
    DijkstraLedgerValidator validator =
        new DijkstraLedgerValidator(
            viewOf(
                Map.of(
                    new Transaction.Input(PARENT_IN, 0),
                    new UtxoEntry(1_000_000, payCred(), MultiAsset.EMPTY, 0),
                    new Transaction.Input(SUB_IN, 0),
                    new UtxoEntry(400_000, payCred(), MultiAsset.EMPTY, 0))),
            new ProtocolParams(0, 0));
    validator.setTreasury(epoch -> OptionalLong.of(1_000L));
    validator.setBlockPath(blockPath);
    if (blockPath) {
      validator.monitorInvalidArm();
    }
    return validator;
  }

  private static DijkstraTx.DecodedTransaction transaction(boolean hierarchy) {
    byte[] body;
    if (hierarchy) {
      byte[] subBody = treasuryBody(SUB_IN, 400_000, false);
      byte[] sub = tx3(subBody, vkeyWitnessSet(vkey(), bodyId(subBody)));
      body = bodyWithSubTransactions(PARENT_IN, 0, ADDRESS, 700_000, 300_000, List.of(sub));
    } else {
      body = treasuryBody(PARENT_IN, 700_000, true);
    }
    return DijkstraTx.decodeTransaction(
        tx3(body, vkeyWitnessSet(vkey(), bodyId(body))), LeiosPrototype.W42);
  }

  private static byte[] treasuryBody(byte[] input, long coin, boolean topLevel) {
    CborWriter writer =
        new CborWriter()
            .writeMapHeader(topLevel ? 4 : 3)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(ADDRESS)
            .writeUInt(1)
            .writeUInt(coin);
    if (topLevel) {
      writer.writeUInt(2).writeUInt(300_000);
    }
    return writer.writeUInt(21).writeUInt(999).toByteArray();
  }

  private static void withTreasuryEnforcement(boolean enforce, Runnable test) {
    String property = MonitoredRule.TREASURY_VALUE.property();
    String previous = System.getProperty(property);
    try {
      System.setProperty(property, Boolean.toString(enforce));
      test.run();
    } finally {
      if (previous == null) {
        System.clearProperty(property);
      } else {
        System.setProperty(property, previous);
      }
    }
  }
}
