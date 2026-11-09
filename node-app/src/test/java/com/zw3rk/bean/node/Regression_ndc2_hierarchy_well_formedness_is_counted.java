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
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * NDC-2 review: a Dijkstra hierarchy is judged on the block path by a fresh Conway delegate per
 * level ({@code DijkstraLedgerValidator.conwayValidator}), and each delegate counts {@link
 * MonitoredRule#SCRIPT_WELL_FORMED} (UTXOW and SUBUTXOW both run {@code validateScriptsWellFormed},
 * {@code Dijkstra/Rules/Utxow.hs:301}, {@code SubUtxow.hs:262-266} at {@code d93c6546}). Before,
 * the delegates were dropped with their counters: the soak read zero for hierarchies whatever they
 * carried, and after a flip a rejection left no count. Now {@link BlockHierarchyJudge} folds them
 * into the leg's validator, which {@link BlockValidator} reads.
 *
 * <p>44aaf87ec graduated the rule to enforced by default, so the count-first cases select its
 * kill-switch {@code -Dcardano.bean.scriptWellFormed.blockEnforce=false} explicitly; the enforced
 * case sets {@code =true} itself.
 */
final class Regression_ndc2_hierarchy_well_formedness_is_counted {

  private static final byte[] SEED = DijkstraSubTxWire.filled(32, 0x5A);
  private static final long SLOT = 4_242L;
  private static final byte[] INPUT_A = DijkstraSubTxWire.filled(32, 0xA8);
  private static final byte[] INPUT_B = DijkstraSubTxWire.filled(32, 0xB8);
  private static final long TWO_ADA = 2_000_000L;
  private static final long PARENT_OUT = 1_800_000L;
  private static final long FEE = 200_000L;

  @BeforeEach
  void armTheDijkstraProjection() {
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.INSTANCE);
  }

  @AfterEach
  void restore() {
    TxLevelProjection.resetForTesting();
    LeiosPrototype.resetForTesting();
    Era.enableDijkstra(true);
  }

  /** The test's intent is the count-only route: select SCRIPT_WELL_FORMED's kill-switch. */
  private String wellFormedSwitch;

  @BeforeEach
  void selectTheCountOnlyRoute() {
    wellFormedSwitch = System.getProperty(MonitoredRule.SCRIPT_WELL_FORMED.property());
    System.setProperty(MonitoredRule.SCRIPT_WELL_FORMED.property(), "false");
  }

  @AfterEach
  void restoreTheKillSwitch() {
    if (wellFormedSwitch == null) {
      System.clearProperty(MonitoredRule.SCRIPT_WELL_FORMED.property());
    } else {
      System.setProperty(MonitoredRule.SCRIPT_WELL_FORMED.property(), wellFormedSwitch);
    }
  }

  private static byte[] malformedV3() {
    return new CborWriter().writeBytes(new byte[] {0x01, 0x00, 0x00}).toByteArray();
  }

  private static byte[] wellFormedV3() {
    return new CborWriter()
        .writeBytes(
            UplcFlatEncoder.encode(
                UplcParser.toDeBruijn(UplcParser.parse("(program 1.0.0 (lam ctx (con unit ())))"))))
        .toByteArray();
  }

  /** {@code {0: address, 1: coin, 3: #6.24(bytes .cbor [3, v3Cbor])}}. */
  private static byte[] outputWithScriptRef(long coin, byte[] v3Cbor) {
    byte[] script =
        new CborWriter().writeArrayHeader(2).writeUInt(3).writeBytes(v3Cbor).toByteArray();
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeBytes(address())
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(3)
        .writeCborInCbor(script)
        .toByteArray();
  }

  /**
   * The balanced hierarchy of the p8 regression, the SUB level's output carrying {@code subRef}
   * (and the parent's, when {@code parentRef} is non-null).
   */
  private static byte[] hierarchy(byte[] subRef, byte[] parentRef) {
    byte[] sub =
        DijkstraSubTxWire.body(
            Map.of(
                0, DijkstraSubTxWire.inputSet(INPUT_A, 0),
                1, DijkstraSubTxWire.outputs(outputWithScriptRef(TWO_ADA, subRef))));
    byte[] parentOut =
        parentRef == null
            ? DijkstraSubTxWire.txOut(address(), PARENT_OUT)
            : outputWithScriptRef(PARENT_OUT, parentRef);
    byte[] parent =
        DijkstraSubTxWire.body(
            Map.of(
                0, DijkstraSubTxWire.inputSet(INPUT_B, 0),
                1, DijkstraSubTxWire.outputs(parentOut),
                2, new CborWriter().writeUInt(FEE).toByteArray(),
                23,
                    DijkstraSubTxWire.subTransactionSet(
                        List.of(DijkstraSubTxWire.tx3(sub, witnesses(Blake2b.hash256(sub)))))));
    return DijkstraSubTxWire.tx3(parent, witnesses(Blake2b.hash256(parent)));
  }

  private static ConwayBlockBody blockBody(byte[]... transactions) {
    CborWriter txs = new CborWriter().writeArrayHeader(transactions.length);
    for (byte[] tx : transactions) {
      txs.writeEncoded(tx);
    }
    byte[] body =
        new CborWriter()
            .writeArrayHeader(4)
            .writeNull()
            .writeEncoded(txs.toByteArray())
            .writeNull()
            .writeNull()
            .toByteArray();
    return ConwayBlockBody.decodeNonSegregated(body, 12, DijkstraTxLevels.INSTANCE);
  }

  private static byte[] witnesses(byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(Ed25519.derivePublicKey(SEED))
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  private static byte[] address() {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, addr, 1, 28);
    return addr;
  }

  private static Map<Transaction.Input, UtxoEntry> seededView() {
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    UtxoEntry twoAda = ConwayTx.decodeTxOutEntry(DijkstraSubTxWire.txOut(address(), TWO_ADA));
    view.put(new Transaction.Input(INPUT_A, 0), twoAda);
    view.put(new Transaction.Input(INPUT_B, 0), twoAda);
    return view;
  }

  // ---- + : a malformed scriptRef at a sub level, and at the parent, is counted --------------

  @Test
  void aMalformedSubLevelScriptRefIsCountedByTheLegValidator() {
    ConwayBlockBody body = blockBody(hierarchy(malformedV3(), null));
    BlockValidator validator = new BlockValidator(seededView(), null, -1, true);

    assertEquals(List.of(), validator.divergences(SLOT, body), "count-first: no divergence line");

    assertEquals(1L, validator.monitoredDivergenceCount(MonitoredRule.SCRIPT_WELL_FORMED));
    assertTrue(validator.monitoredJudged(MonitoredRule.SCRIPT_WELL_FORMED) >= 1);
    assertTrue(
        validator
            .monitoredDivergenceDetails(MonitoredRule.SCRIPT_WELL_FORMED)
            .get(0)
            .contains("MalformedReferenceScripts"));
  }

  @Test
  void aMalformedScriptRefAtEachLevelIsCountedOncePerLevel() {
    ConwayBlockBody body = blockBody(hierarchy(malformedV3(), malformedV3()));
    BlockValidator validator = new BlockValidator(seededView(), null, -1, true);

    assertEquals(List.of(), validator.divergences(SLOT, body));
    assertEquals(2L, validator.monitoredDivergenceCount(MonitoredRule.SCRIPT_WELL_FORMED));
  }

  // ---- - : well-formed scripts are judged and diverge nowhere ---------------------------------

  @Test
  void aWellFormedSubLevelScriptRefIsJudgedAndDivergesNowhere() {
    ConwayBlockBody body = blockBody(hierarchy(wellFormedV3(), null));
    BlockValidator validator = new BlockValidator(seededView(), null, -1, true);

    assertEquals(List.of(), validator.divergences(SLOT, body));
    assertEquals(0L, validator.monitoredDivergenceCount(MonitoredRule.SCRIPT_WELL_FORMED));
    assertTrue(
        validator.monitoredJudged(MonitoredRule.SCRIPT_WELL_FORMED) >= 1,
        "judged > 0: the rule fired, so a zero divergence count is evidence");
  }

  // ---- the flip: enforcing the rule refuses the hierarchy, with the count recorded ------------

  @Test
  void onceEnforcedAMalformedSubLevelScriptRefRefusesTheBlock() {
    String property = MonitoredRule.SCRIPT_WELL_FORMED.property();
    String before = System.getProperty(property);
    System.setProperty(property, "true");
    try {
      ConwayBlockBody body = blockBody(hierarchy(malformedV3(), null));
      BlockValidator validator = new BlockValidator(seededView(), null, -1, true);
      ValidationException refused =
          assertThrows(ValidationException.class, () -> validator.check(SLOT, body));
      assertTrue(refused.getMessage().contains("MalformedReferenceScripts"), refused.getMessage());
      assertFalse(refused.getMessage().isEmpty());
    } finally {
      if (before == null) {
        System.clearProperty(property);
      } else {
        System.setProperty(property, before);
      }
    }
  }

  // ---- the shipped default: with the switch unset the rule refuses -----------------------------

  /** (+) 44aaf87ec's default: SCRIPT_WELL_FORMED is enforced, so unset means refuse, not count. */
  @Test
  void byDefaultAMalformedSubLevelScriptRefRefusesTheBlock() {
    System.clearProperty(MonitoredRule.SCRIPT_WELL_FORMED.property());
    // The validator snapshots the setting at construction, so build it after clearing.
    ConwayBlockBody body = blockBody(hierarchy(malformedV3(), null));
    BlockValidator validator = new BlockValidator(seededView(), null, -1, true);
    ValidationException refused =
        assertThrows(ValidationException.class, () -> validator.check(SLOT, body));
    assertTrue(refused.getMessage().contains("MalformedReferenceScripts"), refused.getMessage());
  }

  /** (+) The parent level of the same hierarchy refuses under the default too. */
  @Test
  void byDefaultAMalformedParentLevelScriptRefRefusesTheBlock() {
    System.clearProperty(MonitoredRule.SCRIPT_WELL_FORMED.property());
    ConwayBlockBody body = blockBody(hierarchy(wellFormedV3(), malformedV3()));
    BlockValidator validator = new BlockValidator(seededView(), null, -1, true);
    ValidationException refused =
        assertThrows(ValidationException.class, () -> validator.check(SLOT, body));
    assertTrue(refused.getMessage().contains("MalformedReferenceScripts"), refused.getMessage());
  }
}
