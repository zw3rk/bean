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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * <b>The from-genesis staking replay folds a Dijkstra {@code sub_transactions} hierarchy exactly
 * as the live follow does</b> — {@link MultiEraStakingReplay} against {@link LedgerStateTracker},
 * on the same block, through the <em>real</em> {@link DijkstraTxLevels}.
 *
 * <p><b>Why this test is the point of shipping the two together.</b> σ drives the leadership
 * threshold. If the boot-time replay folds a hierarchy differently from the live follow, a producer
 * that restarts computes a different σ from the one it had a moment earlier, forges at the wrong
 * rate, and has no way to notice — the failure {@code
 * lode/plan/dijkstra-sub-transaction-fold.md} §5 names as "must never ship half-done". So the
 * agreement is asserted here, in the one module that can drive both.
 *
 * <p>{@code node-app} is also the only module that can reach the real projection <em>and</em> the
 * consensus fold: {@code consensus} may not depend on {@code ledger-dijkstra} (the same
 * ADR-0009 layer), so its own tests drive a fixture projection. This closes that gap.
 *
 * <p><b>Two hierarchies, deliberately.</b> {@link #block()} is the UTxO-only shape magic-164
 * actually carries (parent {@code {0,1,2,23}}, sub {@code {0,1,22}}) and MUST fold on both paths —
 * that is what un-quarantines forging on the producer. {@link #certBearingBlock()} adds a
 * certificate to the sub level and MUST be refused and counted on both paths, because the pin
 * discards a valid parent's sub-level certificate state ({@code Rules/Ledger.hs:390/414/455}) while
 * upstream {@code b5ebf702c} applies it and bean does not know which rev the network runs. Folding
 * on a guess would move σ per pool with no census entry at all.
 */
final class DijkstraSubTransactionStakingFoldTest {

  private static final byte[] PARENT_INPUT = DijkstraSubTxWire.filled(32, 0xA1);
  private static final byte[] SUB_INPUT = DijkstraSubTxWire.filled(32, 0xB2);
  private static final byte[] PARENT_ADDRESS = DijkstraSubTxWire.baseAddress(0x11, 0x71);
  private static final byte[] SUB_ADDRESS = DijkstraSubTxWire.baseAddress(0x12, 0x72);
  private static final byte[] SPENT_ADDRESS = DijkstraSubTxWire.baseAddress(0x13, 0x73);
  private static final Credential PARENT_STAKE =
      Credential.keyHash(DijkstraSubTxWire.stakeKeyHash(0x71));
  private static final Credential SUB_STAKE =
      Credential.keyHash(DijkstraSubTxWire.stakeKeyHash(0x72));
  private static final Credential SPENT_STAKE =
      Credential.keyHash(DijkstraSubTxWire.stakeKeyHash(0x73));
  private static final byte[] SUB_CERT_KEY = DijkstraSubTxWire.filled(28, 0xEE);
  private static final long PARENT_FEE = 200_000L;
  private static final long SLOT = 100L;

  /** (−) With no projection armed the replay drops the whole hierarchy and says so. */
  @Test
  void withoutALevelProjectionTheReplayDropsTheWholeHierarchyAndCountsIt() {
    LedgerState state = seeded();

    MultiEraStakingReplay.applyBlock(
        state,
        block(),
        MultiEraStakingReplay.CommitteeAuthSink.IGNORE,
        TxLevelProjection.CONWAY);

    assertEquals(1, state.sigmaFoldCensus().total(), "the drop must be counted, never silent");
    assertFalse(state.sigmaFoldCensus().clean());
    assertEquals(
        2_000_000L,
        state.utxoStakeOf(SPENT_STAKE),
        "neither level's spend reached σ — both seeded inputs are untouched");
    assertEquals(0L, state.utxoStakeOf(SUB_STAKE), "the sub level never reached σ");
  }

  /** (+) With the real Dijkstra projection every level folds and the census stays clean. */
  @Test
  void theReplayFoldsEveryLevelThroughTheRealDijkstraProjection() {
    LedgerState state = seeded();

    MultiEraStakingReplay.applyBlock(
        state,
        block(),
        MultiEraStakingReplay.CommitteeAuthSink.IGNORE,
        DijkstraTxLevels.INSTANCE);

    assertTrue(
        state.sigmaFoldCensus().clean(),
        "a key-23 block must replay with ZERO σ drops: " + state.sigmaFoldCensus().statusLine());
    assertEquals(0L, state.utxoStakeOf(SPENT_STAKE), "both levels' spends left σ");
    assertEquals(2_000_000L, state.utxoStakeOf(PARENT_STAKE), "the parent's output is in σ");
    assertEquals(1_000_000L, state.utxoStakeOf(SUB_STAKE), "the sub level's output is in σ");
    assertEquals(PARENT_FEE, state.pots().orElseThrow().fees(), "the fee is the parent's, once");
    assertEquals(
        750_000L,
        state.pendingTreasuryDonation(),
        "the sub level's treasury donation applies (Rules/SubUtxo.hs:276)");
  }

  /**
   * (−) <b>The fail-closed half.</b> A sub level carrying a certificate is refused, counted, and
   * leaves σ untouched — on BOTH fold paths. Not one output, not one lovelace of fee, and above all
   * not the registration itself may land: whether the deployed network keeps or discards a sub
   * level's certificate effects is exactly what bean does not know (the pin's {@code
   * Rules/Ledger.hs:390/414/455} discards on a valid parent; upstream {@code b5ebf702c} applies),
   * and a fold that picked one would diverge silently.
   */
  @Test
  void aSubLevelCertificateIsRefusedAndCountedOnBothFoldPaths() {
    LedgerState live = seeded();
    LedgerStateTracker tracker = new LedgerStateTracker(live);
    tracker.setTxLevelProjection(DijkstraTxLevels.INSTANCE);
    tracker.applyBlock(new LedgerPoint(SLOT, Blake2b.hash256(new byte[] {2})), certBearingBlock());

    LedgerState boot = seeded();
    MultiEraStakingReplay.applyBlock(
        boot,
        certBearingBlock(),
        MultiEraStakingReplay.CommitteeAuthSink.IGNORE,
        DijkstraTxLevels.INSTANCE);

    for (LedgerState state : List.of(live, boot)) {
      assertEquals(1, state.sigmaFoldCensus().total(), "the refusal is COUNTED, never silent");
      assertFalse(state.sigmaFoldCensus().clean(), "and the census says so");
      assertEquals(
          2_000_000L,
          state.utxoStakeOf(SPENT_STAKE),
          "nothing was applied in part — both seeded inputs are untouched");
      assertEquals(0L, state.utxoStakeOf(PARENT_STAKE), "not even the parent level folded");
      assertEquals(0L, state.utxoStakeOf(SUB_STAKE), "nor the sub level");
      assertEquals(0L, state.pots().orElseThrow().fees(), "nor the fee");
      assertEquals(0L, state.pendingTreasuryDonation(), "nor the donation");
      assertFalse(
          state.isRegistered(Credential.keyHash(SUB_CERT_KEY)),
          "and above all NOT the ambiguous registration");
    }
  }

  /**
   * <b>The equivalence that gates the increment.</b> The live follow and the from-genesis replay
   * must produce the same σ from the same block — stake by credential, the fee pot, the pending
   * treasury donation, and the registration state.
   */
  @Test
  void theLiveFoldAndTheFromGenesisReplayAgreeOnAHierarchy() {
    LedgerState live = seeded();
    LedgerStateTracker tracker = new LedgerStateTracker(live);
    tracker.setTxLevelProjection(DijkstraTxLevels.INSTANCE);
    tracker.applyBlock(new LedgerPoint(SLOT, Blake2b.hash256(new byte[] {1})), block());

    LedgerState boot = seeded();
    MultiEraStakingReplay.applyBlock(
        boot, block(), MultiEraStakingReplay.CommitteeAuthSink.IGNORE, DijkstraTxLevels.INSTANCE);

    assertTrue(live.sigmaFoldCensus().clean(), live.sigmaFoldCensus().statusLine());
    assertTrue(boot.sigmaFoldCensus().clean(), boot.sigmaFoldCensus().statusLine());
    for (Credential c : List.of(PARENT_STAKE, SUB_STAKE, SPENT_STAKE)) {
      assertEquals(
          live.utxoStakeOf(c),
          boot.utxoStakeOf(c),
          "the live fold and the boot replay must agree on σ for " + c);
    }
    assertEquals(
        live.pots().orElseThrow().fees(),
        boot.pots().orElseThrow().fees(),
        "…and on the fee pot — a hierarchy's fee must be taken once on BOTH paths");
    assertEquals(
        live.pendingTreasuryDonation(),
        boot.pendingTreasuryDonation(),
        "…and on the treasury donation");
    assertEquals(
        live.isRegistered(Credential.keyHash(SUB_CERT_KEY)),
        boot.isRegistered(Credential.keyHash(SUB_CERT_KEY)),
        "…and on the registration state");
  }

  /** A body with no key 23 replays byte-identically with and without the projection. */
  @Test
  void aBlockWithNoHierarchyReplaysIdenticallyWithAndWithoutTheProjection() {
    byte[] plain =
        DijkstraSubTxWire.conwayShapedBody(PARENT_INPUT, 0, PARENT_ADDRESS, 2_000_000, PARENT_FEE);
    byte[] rawBlock = DijkstraSubTxWire.dijkstraRankingBlock(SLOT, List.of(plain));

    LedgerState withIdentity = seeded();
    MultiEraStakingReplay.applyBlock(
        withIdentity,
        rawBlock,
        MultiEraStakingReplay.CommitteeAuthSink.IGNORE,
        TxLevelProjection.CONWAY);
    LedgerState withProjection = seeded();
    MultiEraStakingReplay.applyBlock(
        withProjection,
        rawBlock,
        MultiEraStakingReplay.CommitteeAuthSink.IGNORE,
        DijkstraTxLevels.INSTANCE);

    assertEquals(
        withIdentity.utxoStakeOf(PARENT_STAKE), withProjection.utxoStakeOf(PARENT_STAKE));
    assertEquals(
        withIdentity.pots().orElseThrow().fees(), withProjection.pots().orElseThrow().fees());
    assertTrue(withIdentity.sigmaFoldCensus().clean());
    assertTrue(withProjection.sigmaFoldCensus().clean());
  }

  // ---------------------------------------------------------------------------------------------
  // fixtures
  // ---------------------------------------------------------------------------------------------

  /**
   * One ranking block carrying the hierarchy shape magic-164 actually carries: a parent (input,
   * output, fee) plus one UTxO-only sub level with its own input, its own output and a treasury
   * donation. No certificates, no governance, no withdrawal — nothing whose fold semantics are in
   * doubt.
   */
  private static byte[] block() {
    byte[] subBody =
        DijkstraSubTxWire.body(
            Map.of(
                0, DijkstraSubTxWire.inputSet(SUB_INPUT, 0),
                1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(SUB_ADDRESS, 1_000_000)),
                22, uint(750_000)));
    return blockWithSubBody(subBody);
  }

  /**
   * The same hierarchy with a stake registration (body key 4) on the sub level — the shape whose
   * semantics the pin and upstream HEAD disagree about, and which must therefore be refused.
   */
  private static byte[] certBearingBlock() {
    return blockWithSubBody(
        DijkstraSubTxWire.body(
            Map.of(
                0, DijkstraSubTxWire.inputSet(SUB_INPUT, 0),
                1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(SUB_ADDRESS, 1_000_000)),
                4, DijkstraSubTxWire.stakeRegistrationCerts(SUB_CERT_KEY, 2_000_000),
                22, uint(750_000))));
  }

  /** One ranking block whose single transaction is a parent {@code {0,1,2,23}} over {@code sub}. */
  private static byte[] blockWithSubBody(byte[] subBody) {
    Map<Integer, byte[]> parent = new TreeMap<>();
    parent.put(0, DijkstraSubTxWire.inputSet(PARENT_INPUT, 0));
    parent.put(1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(PARENT_ADDRESS, 2_000_000)));
    parent.put(2, uint(PARENT_FEE));
    parent.put(
        23,
        DijkstraSubTxWire.subTransactionSet(
            List.of(DijkstraSubTxWire.subTransaction(subBody))));
    return DijkstraSubTxWire.dijkstraRankingBlock(SLOT, List.of(DijkstraSubTxWire.body(parent)));
  }

  private static LedgerState seeded() {
    LedgerState state = new LedgerState();
    state.seedPots(new Pots(0, 0, 0));
    state.seedUtxo(new Transaction.Input(PARENT_INPUT, 0), SPENT_ADDRESS, 1_000_000);
    state.seedUtxo(new Transaction.Input(SUB_INPUT, 0), SPENT_ADDRESS, 1_000_000);
    return state;
  }

  private static byte[] uint(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }
}
