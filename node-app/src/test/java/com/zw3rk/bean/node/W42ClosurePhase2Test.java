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
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Under W42 {@link BranchClosures#judgedTransactions} keeps {@code is_valid}, including {@code
 * false}, and a scriptless {@code is_valid = false} is a phase-2 disagreement. A 3-element entry is
 * refused. Below W42 the 3-element entry stays valid and the scriptless disagreement stays
 * unreported.
 */
final class W42ClosurePhase2Test {

  private static final byte[] INPUT = DijkstraSubTxWire.filled(32, 0x61);
  private static final byte[] BODY =
      DijkstraSubTxWire.conwayShapedBody(INPUT, 0, DijkstraSubTxWire.baseAddress(0x11, 0x21), 1, 0);
  private static final byte[] WITS = DijkstraSubTxWire.emptyWitnessSet();

  @AfterEach
  void disarmProjection() {
    TxLevelProjection.resetForTesting();
  }

  @Test
  void aScriptlessFalseFlagIsReportedOnlyUnderW42() {
    byte[] falseTx = TxEnvelope.blockInclusion(BODY, WITS, null, false);
    byte[] trueTx = TxEnvelope.blockInclusion(BODY, WITS, null, true);
    ConwayBlockBody judgedFalse =
        BranchClosures.judgedTransactions(List.of(falseTx), LeiosPrototype.W42);
    ConwayBlockBody judgedTrue =
        BranchClosures.judgedTransactions(List.of(trueTx), LeiosPrototype.W42);
    assertFalse(judgedFalse.transactions().get(0).valid());
    assertTrue(judgedTrue.transactions().get(0).valid());

    BlockValidator validator =
        new BlockValidator(
            new HashMap<>(Map.of(new Transaction.Input(INPUT, 0), UtxoEntry.ofCoin(1))),
            new ProtocolParams(0, 0),
            0);
    validator.setLeiosPrototype(LeiosPrototype.W42);
    String id = HexFormat.of().formatHex(judgedFalse.transactions().get(0).tx().txId());
    List<String> reported = validator.phase2Divergences(judgedFalse);
    assertTrue(
        reported.stream()
            .anyMatch(
                line ->
                    line.contains(id)
                        && line.contains("VALID")
                        && line.contains("is_valid=false")));
    assertTrue(
        validator.phase2Divergences(judgedTrue).stream()
            .noneMatch(line -> line.contains("is_valid=false")));

    long before = BlockValidator.conwayPhase2RefusalCount();
    validator.setPhase2Enforce(true);
    // The branch gate evaluates the same block and must not count a follower refusal.
    validator.phase2Divergences(judgedFalse);
    assertEquals(before, BlockValidator.conwayPhase2RefusalCount());
    ValidationException refused =
        assertThrows(ValidationException.class, () -> validator.check(1, judgedFalse));
    assertTrue(refused.getMessage().contains("is_valid=false"), refused.getMessage());
    assertEquals(before + 1, BlockValidator.conwayPhase2RefusalCount());
    validator.setPhase2Enforce(false);

    validator.setLeiosPrototype(LeiosPrototype.NONE);
    assertTrue(
        validator.phase2Divergences(judgedFalse).stream()
            .noneMatch(line -> line.contains("is_valid=false")));
  }

  @Test
  void scriptlessFalseFlagWithMissingInputIsUnjudged() {
    byte[] entry = TxEnvelope.blockInclusion(BODY, WITS, null, false);
    ConwayBlockBody body = BranchClosures.judgedTransactions(List.of(entry), LeiosPrototype.W42);
    BlockValidator validator =
        new BlockValidator(
            new HashMap<Transaction.Input, UtxoEntry>(), new ProtocolParams(0, 0), 0);
    validator.setLeiosPrototype(LeiosPrototype.W42);
    List<String> outcomes = validator.phase2Divergences(body);
    assertEquals(1, outcomes.size(), outcomes.toString());
    assertTrue(outcomes.getFirst().contains("NOT JUDGED"), outcomes.toString());

    long before = BlockValidator.conwayPhase2RefusalCount();
    validator.setPhase2Enforce(true);
    validator.phase2Divergences(body);
    assertEquals(before, BlockValidator.conwayPhase2RefusalCount());
    ValidationException refused =
        assertThrows(ValidationException.class, () -> validator.check(1, body));
    assertTrue(refused.getMessage().contains("NOT JUDGED"), refused.getMessage());
    assertEquals(before + 1, BlockValidator.conwayPhase2RefusalCount());
  }

  /** Two refusing transactions are one refused block, so the counter moves once. */
  @Test
  void twoRefusingTransactionsCountAsOneBlock() {
    byte[] falseTx = TxEnvelope.blockInclusion(BODY, WITS, null, false);
    ConwayBlockBody body =
        BranchClosures.judgedTransactions(List.of(falseTx, falseTx), LeiosPrototype.W42);
    BlockValidator validator =
        new BlockValidator(
            new HashMap<>(Map.of(new Transaction.Input(INPUT, 0), UtxoEntry.ofCoin(1))),
            new ProtocolParams(0, 0),
            0);
    validator.setLeiosPrototype(LeiosPrototype.W42);
    validator.setPhase2Enforce(true);
    List<String> lines = validator.phase2Divergences(body);
    assertEquals(2, lines.size(), lines.toString());
    long before = BlockValidator.conwayPhase2RefusalCount();
    assertThrows(ValidationException.class, () -> validator.check(1, body));
    assertEquals(before + 1, BlockValidator.conwayPhase2RefusalCount());
  }

  @Test
  void aThreeElementEntryIsJudgedBelowW42AndRefusedUnderW42() {
    byte[] three = TxEnvelope.dijkstra(BODY, WITS, null);
    ConwayBlockBody belowW42 =
        BranchClosures.judgedTransactions(List.of(three), LeiosPrototype.NONE);
    assertEquals(1, belowW42.transactions().size());
    assertTrue(belowW42.transactions().get(0).valid());
    assertThrows(
        IllegalStateException.class,
        () -> BranchClosures.judgedTransactions(List.of(three), LeiosPrototype.W42));
  }

  @Test
  void aHierarchyKeepsAFalseFlagUnderW42() {
    TxLevelProjection.arm(
        new TxLevelProjection() {
          @Override
          public boolean isHierarchy(byte[] rawBody) {
            return false;
          }

          @Override
          public List<TxLevelProjection.TxLevel> levelsOf(byte[] rawBody) {
            throw new UnsupportedOperationException();
          }

          @Override
          public void requireEraDecodes(
              byte[] rawBody, byte[] rawWitnessSet, RuntimeException conwayRefusal) {}
        });
    byte[] hierarchy =
        DijkstraSubTxWire.body(
            Map.of(
                0, DijkstraSubTxWire.inputSet(INPUT, 0),
                1,
                    DijkstraSubTxWire.outputs(
                        DijkstraSubTxWire.txOut(DijkstraSubTxWire.baseAddress(0x11, 0x21), 1)),
                2, new CborWriter().writeUInt(0).toByteArray(),
                23, new CborWriter().writeArrayHeader(0).toByteArray()));
    byte[] entry = TxEnvelope.blockInclusion(hierarchy, WITS, null, false);
    ConwayBlockBody judged = BranchClosures.judgedTransactions(List.of(entry), LeiosPrototype.W42);
    assertEquals(1, judged.transactions().size());
    assertFalse(judged.transactions().get(0).decoded());
    assertFalse(judged.transactions().get(0).valid());

    ConwayBlockBody dropped =
        BranchClosures.judgedTransactions(List.of(entry), LeiosPrototype.NONE);
    assertTrue(dropped.transactions().isEmpty());
  }
}
