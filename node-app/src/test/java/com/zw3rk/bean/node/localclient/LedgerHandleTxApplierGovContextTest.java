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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovStateChecks;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import com.zw3rk.bean.node.BlockValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

/** Gate B must judge proposals using the same enacted context as RB hierarchy validation. */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
final class LedgerHandleTxApplierGovContextTest {
  private static final byte[] SEED = DijkstraSubTxWire.filled(32, 0x51);
  private static final byte[] INPUT = DijkstraSubTxWire.filled(32, 0xA1);
  private static final LedgerValidator.HardForkBase BASE =
      new LedgerValidator.HardForkBase(new Governance.ProtocolVersion(12, 0), Optional.empty());

  @Test
  void rejectsNonSuccessorButAcceptsSuccessorWithoutMutatingBase(@TempDir Path dir)
      throws Exception {
    try (var store = settled(dir)) {
      LedgerHandle base = LedgerHandle.base(store);
      ValidationException failure = assertThrows(ValidationException.class,
          () -> applier(BASE, null).applyDecoded(base, transaction(hardFork(3))));
      assertTrue(failure.getMessage().contains("ProposalCantFollow"), failure.getMessage());
      assertEquals(1, applier(BASE, null).applyDecoded(base, transaction(hardFork(1))).depth());
      assertEquals(0, base.depth());
      assertTrue(base.get(INPUT, 0).isPresent());
    }
  }

  @Test
  void guardrailsContextRejectsMismatchAndAcceptsMatch(@TempDir Path dir) throws Exception {
    String property = MonitoredRule.GOV_GUARDRAILS.property();
    String old = System.getProperty(property);
    System.setProperty(property, "true");
    try (var store = settled(dir)) {
      LedgerHandle base = LedgerHandle.base(store);
      var view = new LedgerValidator.EnactedGovView(
          GovStateChecks.PrevRoots.GENESIS, Optional.of(new byte[28]));
      ValidationException failure = assertThrows(ValidationException.class,
          () -> applier(BASE, view).applyDecoded(base, transaction(parameterChange(null))));
      assertTrue(failure.getMessage().contains("InvalidGuardrailsScriptHash"), failure.getMessage());
      var noGuardrails = new LedgerValidator.EnactedGovView(
          GovStateChecks.PrevRoots.GENESIS, Optional.empty());
      assertEquals(1,
          applier(BASE, noGuardrails).applyDecoded(base, transaction(parameterChange(null))).depth());
      assertEquals(0, base.depth());
      assertTrue(base.get(INPUT, 0).isPresent());
    } finally {
      if (old == null) {
        System.clearProperty(property);
      } else {
        System.setProperty(property, old);
      }
    }
  }

  @Test
  void rbContextSourceQualifiesEbEpochExactlyLikeHierarchyValidation() {
    BlockValidator validator = new BlockValidator(Map.of(), new ProtocolParams(0, 0), -1, false);
    var view = new LedgerValidator.EnactedGovView(
        GovStateChecks.PrevRoots.GENESIS, Optional.empty());
    validator.setHardForkBaseSource(() -> BASE);
    validator.setEnactedGovViewSource(() -> view);
    validator.setEpochOfSlot(slot -> slot / 100);
    validator.setTickedLedger(new TickedLedgerView.Source() {
      @Override
      public long currentEpoch() {
        return 1;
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
    assertSame(BASE, validator.hardForkBaseForSlot(150));
    assertFalse(validator.hardForkBaseForSlot(150).boundaryPending());
    assertSame(view, validator.enactedGovViewForSlot(150));
    assertTrue(validator.hardForkBaseForSlot(200).boundaryPending());
    assertNull(validator.enactedGovViewForSlot(200));
  }

  private static LedgerHandleTxApplier applier(
      LedgerValidator.HardForkBase base, LedgerValidator.EnactedGovView view) {
    return new LedgerHandleTxApplier(
        100, new ProtocolParams(0, 0), -1, null, GovState.EMPTY, false, base, view);
  }

  private static LsmUtxoStore settled(Path dir) throws Exception {
    byte[] address = new byte[29];
    address[0] = 0x60;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, address, 1, 28);
    LsmUtxoStore store = LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY);
    store.put(INPUT, 0, DijkstraSubTxWire.txOut(address, 100), 5);
    store.flush(5);
    return store;
  }

  private static byte[] hardFork(long minor) {
    return new CborWriter().writeArrayHeader(3).writeUInt(1).writeNull()
        .writeArrayHeader(2).writeUInt(12).writeUInt(minor).toByteArray();
  }

  private static byte[] parameterChange(byte[] guardrail) {
    CborWriter writer = new CborWriter().writeArrayHeader(4).writeUInt(0).writeNull()
        .writeMapHeader(1).writeUInt(0).writeUInt(1);
    if (guardrail == null) {
      writer.writeNull();
    } else {
      writer.writeBytes(guardrail);
    }
    return writer.toByteArray();
  }

  private static DijkstraTx.DecodedTransaction transaction(byte[] action) {
    byte[] account = new byte[29];
    account[0] = (byte) 0xE0;
    byte[] proposals = new CborWriter().writeTag(258).writeArrayHeader(1)
        .writeArrayHeader(4).writeUInt(0).writeBytes(account).writeEncoded(action)
        .writeArrayHeader(2).writeText("https://example.invalid/gov")
        .writeBytes(new byte[32]).toByteArray();
    Map<Integer, byte[]> fields = new HashMap<>();
    fields.put(0, DijkstraSubTxWire.inputSet(INPUT, 0));
    fields.put(1, DijkstraSubTxWire.outputs(
        DijkstraSubTxWire.txOut(DijkstraSubTxWire.enterpriseAddress(), 100)));
    fields.put(2, new CborWriter().writeUInt(0).toByteArray());
    fields.put(20, proposals);
    byte[] body = DijkstraSubTxWire.body(fields);
    byte[] witnesses = new CborWriter().writeMapHeader(1).writeUInt(0)
        .writeArrayHeader(1).writeArrayHeader(2).writeBytes(Ed25519.derivePublicKey(SEED))
        .writeBytes(Ed25519.sign(SEED, Blake2b.hash256(body))).toByteArray();
    return DijkstraTx.decodeTransaction(DijkstraSubTxWire.tx3(body, witnesses), LeiosPrototype.W42);
  }
}
