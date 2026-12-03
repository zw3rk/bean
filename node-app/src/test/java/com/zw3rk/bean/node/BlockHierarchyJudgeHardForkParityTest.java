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
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovStateChecks;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

/** The production block path must carry its policy and epoch context into every hierarchy. */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
final class BlockHierarchyJudgeHardForkParityTest {
  private static final byte[] SEED = DijkstraSubTxWire.filled(32, 0x51);
  private static final byte[] PARENT_IN = DijkstraSubTxWire.filled(32, 0xA1);
  private static final byte[] SUB_IN = DijkstraSubTxWire.filled(32, 0xB2);
  private static final long SLOT = 4_242L;
  private String oldIntegrity;
  private String oldPrevious;

  @BeforeEach
  void arm() {
    oldIntegrity = System.getProperty(LedgerValidator.SCRIPT_INTEGRITY_BLOCK_ENFORCE);
    oldPrevious = System.getProperty(MonitoredRule.GOV_PREV_ACTION.property());
    System.clearProperty(LedgerValidator.SCRIPT_INTEGRITY_BLOCK_ENFORCE);
    System.setProperty(MonitoredRule.GOV_PREV_ACTION.property(), "true");
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.INSTANCE);
  }

  @AfterEach
  void restore() {
    restoreProperty(LedgerValidator.SCRIPT_INTEGRITY_BLOCK_ENFORCE, oldIntegrity);
    restoreProperty(MonitoredRule.GOV_PREV_ACTION.property(), oldPrevious);
    TxLevelProjection.resetForTesting();
    LeiosPrototype.resetForTesting();
  }

  @Test
  void nonSuccessorsAreRejectedAtBothLevelsAndAcrossTheBoundary() {
    for (boolean sub : List.of(false, true)) {
      for (long stateEpoch : List.of(41L, 42L)) {
        List<String> failures =
            validator(stateEpoch, true).divergences(SLOT, block(sub, null, 12, 3));
        assertEquals(1, failures.size(), failures.toString());
        assertTrue(failures.getFirst().contains("ProposalCantFollow"), failures.toString());
      }
    }
  }

  @Test
  void successorsAreAcceptedAtBothLevels() {
    for (boolean sub : List.of(false, true)) {
      assertEquals(List.of(), validator(42, true).divergences(SLOT, block(sub, null, 12, 1)));
    }
  }

  @Test
  void nonSuccessorChainedToEnactedRootIsRejectedAtBothLevels() {
    for (boolean sub : List.of(false, true)) {
      byte[] root = DijkstraSubTxWire.filled(32, 0x71);
      List<String> failures =
          validator(42, true, root).divergences(SLOT, block(sub, root, 12, 3));
      assertTrue(
          failures.stream().anyMatch(f -> f.contains("ProposalCantFollow")), failures.toString());
      // Same proposal with a different dangling parent (neither root nor tabled) is unjudged.
      byte[] other = DijkstraSubTxWire.filled(32, 0x72);
      assertEquals(List.of(), validator(42, true, root).divergences(SLOT, block(sub, other, 12, 3)));
    }
  }

  @Test
  void enactedRootsArePassedOnlyWithinTheStatesEpoch() {
    for (boolean sub : List.of(false, true)) {
      BlockValidator sameEpoch = validator(42, false, null);
      BlockValidator priorEpoch = validator(41, false, null);
      // Enacted roots are wired in the state's epoch and withheld across an unseen boundary.
      assertEquals(List.of(), sameEpoch.divergences(SLOT, block(sub, null, 12, 1)));
      assertEquals(List.of(), priorEpoch.divergences(SLOT, block(sub, null, 12, 1)));
    }
  }

  private static BlockValidator validator(long stateEpoch, boolean withBase) {
    return validator(stateEpoch, withBase, null);
  }

  private static BlockValidator validator(long stateEpoch, boolean withBase, byte[] baseRootTxId) {
    Credential payment = Credential.keyHash(Blake2b.hash224(Ed25519.derivePublicKey(SEED)));
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    view.put(new Transaction.Input(PARENT_IN, 0), new UtxoEntry(100, payment, MultiAsset.EMPTY));
    view.put(new Transaction.Input(SUB_IN, 0), new UtxoEntry(100, payment, MultiAsset.EMPTY));
    BlockValidator validator = new BlockValidator(view, new ProtocolParams(0, 0), -1, false);
    validator.setLeiosPrototype(LeiosPrototype.W42);
    validator.setEpochOfSlot(slot -> slot / 100);
    validator.setEnactedProtocolMajor(() -> 12);
    validator.setGovStateSource(() -> GovState.EMPTY);
    if (withBase) {
      Optional<Governance.GovActionId> root =
          baseRootTxId == null
              ? Optional.empty()
              : Optional.of(new Governance.GovActionId(baseRootTxId, 0));
      validator.setHardForkBaseSource(
          () -> new LedgerValidator.HardForkBase(new Governance.ProtocolVersion(12, 0), root));
    }
    GovStateChecks.PrevRoots roots =
        withBase
            ? GovStateChecks.PrevRoots.GENESIS
            : new GovStateChecks.PrevRoots(
                Optional.empty(),
                Optional.of(new Governance.GovActionId(DijkstraSubTxWire.filled(32, 0x71), 0)),
                Optional.empty(),
                Optional.empty());
    validator.setEnactedGovViewSource(() -> new LedgerValidator.EnactedGovView(roots, null));
    validator.setTickedLedger(
        new TickedLedgerView.Source() {
          @Override
          public long currentEpoch() {
            return stateEpoch;
          }

          @Override
          public Optional<TickedLedgerView> tickedView(TickedLedgerView.Request request) {
            return Optional.empty();
          }

          @Override
          public Set<String> poolsChangedAtBoundary(long epoch) {
            return Set.of();
          }
        });
    return validator;
  }

  private static ConwayBlockBody block(
      boolean proposalInSub, byte[] previous, long major, long minor) {
    Map<Integer, byte[]> subFields = fields(SUB_IN);
    Map<Integer, byte[]> topFields = fields(PARENT_IN);
    topFields.put(2, new CborWriter().writeUInt(0).toByteArray());
    (proposalInSub ? subFields : topFields).put(20, proposal(previous, major, minor));
    byte[] sub = signed(DijkstraSubTxWire.body(subFields));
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

  private static byte[] proposal(byte[] previous, long major, long minor) {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    CborWriter writer =
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(0)
            .writeBytes(rewardAccount)
            .writeArrayHeader(3)
            .writeUInt(1);
    if (previous == null) {
      writer.writeNull();
    } else {
      writer.writeArrayHeader(2).writeBytes(previous).writeUInt(0);
    }
    return writer
        .writeArrayHeader(2)
        .writeUInt(major)
        .writeUInt(minor)
        .writeArrayHeader(2)
        .writeText("https://example.invalid/hf")
        .writeBytes(new byte[32])
        .toByteArray();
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
