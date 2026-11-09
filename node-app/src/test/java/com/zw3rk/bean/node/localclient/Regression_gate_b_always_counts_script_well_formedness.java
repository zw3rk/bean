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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.BlockValidator;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * OWNER DECISION 2026-11-09: Leios Gate B (the fold of a certified, followed EB closure, {@link
 * LedgerHandleTxApplier}) ALWAYS counts {@link MonitoredRule#SCRIPT_WELL_FORMED} and never enforces
 * it, whatever {@code -Dcardano.bean.scriptWellFormed.blockEnforce} says (unset, true or false).
 * Upstream folds a certified closure with {@code ruleApplyTxValidation @"LEDGER" ValidateNone}
 * (Shelley/Ledger/Leios.hs {@code applyLeiosClosure}), so a bean-only verdict must never decide
 * whether a certified closure applies. The control case pins that the followed-block Dijkstra
 * hierarchy judge keeps the rule's configured posture (enforced by default).
 */
final class Regression_gate_b_always_counts_script_well_formedness {

  private static final String PROP = MonitoredRule.SCRIPT_WELL_FORMED.property();
  private final String before = System.getProperty(PROP);

  @AfterEach
  void restore() {
    if (before == null) {
      System.clearProperty(PROP);
    } else {
      System.setProperty(PROP, before);
    }
    TxLevelProjection.resetForTesting();
    LeiosPrototype.resetForTesting();
    Era.enableDijkstra(true);
  }

  // ---- Gate B fixtures (copied from Regression_ndc2_gate_b_counts_script_well_formedness) -----

  private static final byte[] SEED = filled(32, 0x42);
  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final long SLOT = 100;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }

  /** A V3 script that does not deserialise: the version header and no term (the 00256 shape). */
  private static byte[] malformedV3() {
    return new CborWriter().writeBytes(new byte[] {0x01, 0x00, 0x00}).toByteArray();
  }

  private static byte[] outputWithScriptRef(byte[] address, long coin, byte[] v3Cbor) {
    byte[] script =
        new CborWriter().writeArrayHeader(2).writeUInt(3).writeBytes(v3Cbor).toByteArray();
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(3)
        .writeCborInCbor(script)
        .toByteArray();
  }

  private static byte[] body(byte[] inputTxId, byte[] output, long fee) {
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
        .writeEncoded(output)
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
  }

  private static byte[] vkeyWitnessSet(byte[] vkey, byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  private record Closure(byte[] inputTxId, byte[] inputOutput, byte[] tx) {}

  /** One Dijkstra transaction spending a 1.17-ada input into one output carrying {@code script}. */
  private static Closure closureWith(byte[] v3Cbor) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] address = enterprise(Blake2b.hash224(vkey));
    byte[] inputTxId = filled(32, 0xAB);
    byte[] inputOutput =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(1_170_000)
            .toByteArray();
    byte[] rawBody = body(inputTxId, outputWithScriptRef(address, 1_000_000, v3Cbor), 170_000);
    byte[] tx =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(rawBody)
            .writeEncoded(vkeyWitnessSet(vkey, Blake2b.hash256(rawBody)))
            .writeNull()
            .toByteArray();
    return new Closure(inputTxId, inputOutput, tx);
  }

  private static LsmUtxoStore settled(Path dir, Closure c) throws IOException {
    LsmUtxoStore s = LsmUtxoStore.create(dir, BPK);
    s.put(c.inputTxId(), 0, c.inputOutput(), 5);
    s.flush(5);
    return s;
  }

  private static void assertCountedOnceAndFolded(Path dir) throws Exception {
    Closure c = closureWith(malformedV3());
    try (LsmUtxoStore s = settled(dir, c)) {
      LedgerHandleTxApplier applier = new LedgerHandleTxApplier(SLOT);
      LedgerHandle next = applier.apply(LedgerHandle.base(s), c.tx());
      assertTrue(next.get(c.inputTxId(), 0).isEmpty(), "the closure entry is folded: input spent");
      assertEquals(1, applier.monitoredDivergenceCount(MonitoredRule.SCRIPT_WELL_FORMED));
      assertTrue(
          applier
              .monitoredDivergenceDetails(MonitoredRule.SCRIPT_WELL_FORMED)
              .get(0)
              .contains("MalformedReferenceScripts"));
    }
  }

  /** (+) The shipped default (enforced on the block path) does not enforce at Gate B. */
  @Test
  void withThePropertyUnsetAMalformedScriptRefIsCountedOnceAndTheClosureEntryFolds(
      @TempDir Path dir) throws Exception {
    System.clearProperty(PROP);
    assertCountedOnceAndFolded(dir);
  }

  /** (+) Even an explicit {@code =true} does not make Gate B refuse. */
  @Test
  void withThePropertyTrueAMalformedScriptRefIsStillCountedOnceAndTheClosureEntryFolds(
      @TempDir Path dir) throws Exception {
    System.setProperty(PROP, "true");
    assertCountedOnceAndFolded(dir);
  }

  // ---- control: the followed-block hierarchy judge still refuses by default -------------------

  private static final byte[] INPUT_A = DijkstraSubTxWire.filled(32, 0xA8);
  private static final byte[] INPUT_B = DijkstraSubTxWire.filled(32, 0xB8);
  private static final long TWO_ADA = 2_000_000L;
  private static final long PARENT_OUT = 1_800_000L;
  private static final long FEE = 200_000L;
  private static final long BLOCK_SLOT = 4_242L;

  private static byte[] address() {
    return enterprise(Blake2b.hash224(Ed25519.derivePublicKey(SEED)));
  }

  private static byte[] witnesses(byte[] bodyId) {
    return vkeyWitnessSet(Ed25519.derivePublicKey(SEED), bodyId);
  }

  /** The balanced p8 hierarchy, the SUB level's output carrying a malformed script ref. */
  private static byte[] hierarchyWithMalformedSubRef() {
    byte[] sub =
        DijkstraSubTxWire.body(
            Map.of(
                0, DijkstraSubTxWire.inputSet(INPUT_A, 0),
                1,
                    DijkstraSubTxWire.outputs(
                        outputWithScriptRef(address(), TWO_ADA, malformedV3()))));
    byte[] parent =
        DijkstraSubTxWire.body(
            Map.of(
                0, DijkstraSubTxWire.inputSet(INPUT_B, 0),
                1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(address(), PARENT_OUT)),
                2, new CborWriter().writeUInt(FEE).toByteArray(),
                23,
                    DijkstraSubTxWire.subTransactionSet(
                        List.of(DijkstraSubTxWire.tx3(sub, witnesses(Blake2b.hash256(sub)))))));
    return DijkstraSubTxWire.tx3(parent, witnesses(Blake2b.hash256(parent)));
  }

  private static ConwayBlockBody blockBody(byte[] tx) {
    byte[] txs = new CborWriter().writeArrayHeader(1).writeEncoded(tx).toByteArray();
    byte[] body =
        new CborWriter()
            .writeArrayHeader(4)
            .writeNull()
            .writeEncoded(txs)
            .writeNull()
            .writeNull()
            .toByteArray();
    return ConwayBlockBody.decodeNonSegregated(body, 12, DijkstraTxLevels.INSTANCE);
  }

  private static Map<Transaction.Input, UtxoEntry> seededView() {
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    UtxoEntry twoAda = ConwayTx.decodeTxOutEntry(DijkstraSubTxWire.txOut(address(), TWO_ADA));
    view.put(new Transaction.Input(INPUT_A, 0), twoAda);
    view.put(new Transaction.Input(INPUT_B, 0), twoAda);
    return view;
  }

  /** (-) Control: the followed-block path is NOT Gate B; unset still refuses the block. */
  @Test
  void theFollowedBlockHierarchyJudgeStillRefusesAMalformedSubLevelScriptRefByDefault() {
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.INSTANCE);
    System.clearProperty(PROP);
    // The validator snapshots the setting at construction, so build it after clearing.
    ConwayBlockBody body = blockBody(hierarchyWithMalformedSubRef());
    BlockValidator validator = new BlockValidator(seededView(), null, -1, true);
    ValidationException refused =
        assertThrows(ValidationException.class, () -> validator.check(BLOCK_SLOT, body));
    assertTrue(refused.getMessage().contains("MalformedReferenceScripts"), refused.getMessage());
  }
}
