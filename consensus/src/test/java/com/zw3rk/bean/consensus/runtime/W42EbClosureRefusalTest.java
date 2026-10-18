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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.consensus.utxo.UtxoBlockDiff;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.IncrementalStake;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * One W42 decode verdict. A closure entry that is not a 4-element {@code block_transaction} throws
 * from the UTxO diff, from the σ fold, and from the governance fold, and none of the three keeps
 * the closure. The from-genesis rebuild folds governance before σ and has no UTxO sink, so
 * governance has to refuse on its own: a drop there would survive the later σ rollback, because
 * {@link GovernanceTracker#droppedTxCount()} is not rewound.
 */
final class W42EbClosureRefusalTest {

  private static final long PARENT_SLOT = 50L;
  private static final long SLOT = 100L;
  private static final byte[] REGULAR_IN = DijkstraSubTxWire.filled(32, 0x11);
  private static final byte[] COLL_IN = DijkstraSubTxWire.filled(32, 0x22);
  private static final byte[] CERT_KEY = DijkstraSubTxWire.filled(28, 0x55);
  private static final Credential CERT = Credential.keyHash(CERT_KEY);

  @AfterEach
  void disarm() {
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
    LeiosPrototype.resetForTesting();
  }

  @Test
  void aThreeElementEntryLeavesUtxoSigmaAndGovernanceUnchanged() {
    byte[] three = threeElement(stakeBody());
    byte[] block = DijkstraSubTxWire.dijkstraRankingBlock(SLOT, List.of());

    Map<UtxoKey, UtxoLookup> utxo = new LinkedHashMap<>();
    utxo.put(new UtxoKey(REGULAR_IN, 0), UtxoLookup.TOMBSTONE);
    Map<UtxoKey, UtxoLookup> utxoBefore = new LinkedHashMap<>(utxo);
    assertThrows(
        IllegalStateException.class,
        () -> {
          Map<UtxoKey, UtxoLookup> diff =
              UtxoBlockDiff.of(
                  new ConwayBlockBody(List.of()),
                  List.of(three),
                  TxLevelProjection.CONWAY,
                  LeiosPrototype.W42);
          utxo.putAll(diff);
        });
    assertEquals(utxoBefore, utxo);

    LedgerState sigmaState = seededSigma();
    Map<Transaction.Input, IncrementalStake.StakeRef> stakeBefore =
        new HashMap<>(sigmaState.incrementalStakeIndex());
    LedgerStateTracker sigma = new LedgerStateTracker(sigmaState);
    arm();
    assertThrows(
        IllegalStateException.class, () -> sigma.applyBlock(point(SLOT), block, List.of(three)));
    assertEquals(stakeBefore, sigmaState.incrementalStakeIndex());
    assertFalse(sigmaState.isRegistered(CERT));

    GovernanceTracker governance = new GovernanceTracker();
    assertThrows(
        IllegalStateException.class,
        () -> governance.applyBlock(point(SLOT), block, List.of(three)));
    assertEquals(0, governance.govState().tabledCount());
    assertEquals(0, governance.droppedTxCount());
    assertEquals("", governance.lastDropReason());

    // From-genesis order: governance, then σ. No UTxO sink on that rebuild.
    GovernanceTracker rebuildGov = new GovernanceTracker();
    LedgerState rebuildSigmaState = seededSigma();
    LedgerStateTracker rebuildSigma = new LedgerStateTracker(rebuildSigmaState);
    byte[] parentBlock = DijkstraSubTxWire.dijkstraRankingBlock(PARENT_SLOT, List.of());
    rebuildGov.applyBlock(point(PARENT_SLOT), parentBlock);
    rebuildSigma.applyBlock(point(PARENT_SLOT), parentBlock);
    Map<Transaction.Input, IncrementalStake.StakeRef> rebuildStake =
        new HashMap<>(rebuildSigmaState.incrementalStakeIndex());
    long drops = rebuildGov.droppedTxCount();
    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () ->
                new CompositeBlockSink(List.of(rebuildGov, rebuildSigma))
                    .applyBlock(point(SLOT), block, List.of(three)));
    assertTrue(refused.getMessage().contains("must have 4"));
    assertEquals(drops, rebuildGov.droppedTxCount());
    assertEquals("", rebuildGov.lastDropReason());
    assertEquals(0, rebuildGov.govState().tabledCount());
    assertEquals(rebuildStake, rebuildSigmaState.incrementalStakeIndex());
    assertFalse(rebuildSigmaState.isRegistered(CERT));
    assertEquals(utxoBefore, utxo);
  }

  @Test
  void aLaterThreeElementEntryDoesNotTableTheEarlierProposal() {
    byte[] proposal = proposalStakeBody();
    byte[] wits = DijkstraSubTxWire.emptyWitnessSet();
    byte[] good = TxEnvelope.blockInclusion(proposal, wits, null, true);
    byte[] three = threeElement(proposal);
    byte[] block = DijkstraSubTxWire.dijkstraRankingBlock(SLOT, List.of());
    arm();

    GovernanceTracker accepted = new GovernanceTracker();
    accepted.applyBlock(point(PARENT_SLOT), blockAt(PARENT_SLOT), List.of(good));
    assertEquals(1, accepted.govState().tabledCount());

    GovernanceTracker refused = new GovernanceTracker();
    assertThrows(
        IllegalStateException.class,
        () -> refused.applyBlock(point(SLOT), block, List.of(good, three)));
    assertEquals(0, refused.govState().tabledCount());
    assertEquals(0, refused.droppedTxCount());
    assertEquals("", refused.lastDropReason());
  }

  @Test
  void belowW42AThreeElementEntryIsNotAGovernanceRefusal() {
    GovernanceTracker governance = new GovernanceTracker();
    governance.applyBlock(
        point(SLOT),
        DijkstraSubTxWire.dijkstraRankingBlock(SLOT, List.of()),
        List.of(threeElement(stakeBody())));
    assertEquals(0, governance.droppedTxCount());
    assertEquals("", governance.lastDropReason());
    assertEquals(0, governance.govState().tabledCount());
  }

  private static void arm() {
    System.setProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42, "true");
    LeiosPrototype.arm(LeiosPrototype.W42);
  }

  private static byte[] threeElement(byte[] body) {
    return TxEnvelope.dijkstra(body, DijkstraSubTxWire.emptyWitnessSet(), null);
  }

  private static byte[] blockAt(long slot) {
    return DijkstraSubTxWire.dijkstraRankingBlock(slot, List.of());
  }

  private static byte[] stakeBody() {
    return DijkstraSubTxWire.body(
        Map.of(
            0, DijkstraSubTxWire.inputSet(REGULAR_IN, 0),
            1,
                DijkstraSubTxWire.outputs(
                    DijkstraSubTxWire.txOut(DijkstraSubTxWire.baseAddress(0x33, 0x43), 900_000)),
            2, new CborWriter().writeUInt(0).toByteArray(),
            4, DijkstraSubTxWire.stakeRegistrationCerts(CERT_KEY, 2_000_000),
            13, DijkstraSubTxWire.inputSet(COLL_IN, 0),
            16, DijkstraSubTxWire.txOut(DijkstraSubTxWire.baseAddress(0x34, 0x44), 50_000)));
  }

  /** The stake body plus one InfoAction, so a 4-element entry tables a proposal. */
  private static byte[] proposalStakeBody() {
    Map<Integer, byte[]> fields = new HashMap<>();
    fields.put(0, DijkstraSubTxWire.inputSet(REGULAR_IN, 0));
    fields.put(
        1,
        DijkstraSubTxWire.outputs(
            DijkstraSubTxWire.txOut(DijkstraSubTxWire.baseAddress(0x33, 0x43), 900_000)));
    fields.put(2, new CborWriter().writeUInt(0).toByteArray());
    fields.put(4, DijkstraSubTxWire.stakeRegistrationCerts(CERT_KEY, 2_000_000));
    fields.put(13, DijkstraSubTxWire.inputSet(COLL_IN, 0));
    fields.put(16, DijkstraSubTxWire.txOut(DijkstraSubTxWire.baseAddress(0x34, 0x44), 50_000));
    fields.put(20, proposalProcedures());
    return DijkstraSubTxWire.body(fields);
  }

  private static byte[] proposalProcedures() {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(1_000_000L)
            .writeBytes(DijkstraSubTxWire.filled(29, 0xE0))
            .writeArrayHeader(1)
            .writeUInt(6);
    w.writeArrayHeader(2)
        .writeText("https://bean.example/p")
        .writeBytes(DijkstraSubTxWire.filled(32, 2));
    return w.toByteArray();
  }

  private static LedgerState seededSigma() {
    LedgerState state = new LedgerState();
    state.seedPots(new Pots(0, 0, 0));
    state.seedUtxo(
        new Transaction.Input(REGULAR_IN, 0),
        DijkstraSubTxWire.baseAddress(0x31, 0x41),
        1_000_000L);
    state.seedUtxo(
        new Transaction.Input(COLL_IN, 0), DijkstraSubTxWire.baseAddress(0x32, 0x42), 800_000L);
    return state;
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, Blake2b.hash256(new byte[] {(byte) slot}));
  }
}
