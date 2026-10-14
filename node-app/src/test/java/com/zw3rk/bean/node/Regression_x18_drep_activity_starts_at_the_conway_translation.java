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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * X18: a from-genesis fold of a chain that has eras before Conway tracks the DRep expiries from its
 * Conway translation on, at protocol major 9, as the chain does.
 *
 * <p>Upstream builds the Conway certificate state from {@code def} at the translation
 * (cardano-ledger {@code a8202cd7f3} {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Translation.hs:156-163}; {@code :153-160} in the
 * relays' {@code cardano-ledger-conway-1.22.1.0}): no DRep, {@code vsNumDormantEpochs = 0} ({@code
 * State/VState.hs:75-76} in both). The hard-fork combinator translates and then ticks in the new
 * era (ouroboros-consensus {@code HardFork/Combinator/Ledger.hs:165-204}), so the Conway EPOCH rule
 * runs at the entry boundary, finds no proposal and counts it ({@code Rules/Epoch.hs:201-205},
 * called at {@code :345}; relays {@code :204-208}, {@code :348}): the counter is 1 when the first
 * Conway transaction is applied. The era begins at protocol major 9, the bootstrap phase ({@code
 * Conway/Era.hs:257-258}, {@code hardforkConwayBootstrapPhase}; relays {@code :175-176}), in which
 * a {@code reg_drep} sets {@code drepExpiry = epoch + dRepActivity} without the counter ({@code
 * Rules/GovCert.hs:278-292}, {@code computeDRepExpiryVersioned}; relays {@code :281-295}).
 *
 * <p>The chains here have a Shelley genesis at protocol major 6 (as preview's).
 */
final class Regression_x18_drep_activity_starts_at_the_conway_translation {

  private static final long ENTRY_EPOCH = 2L;

  /** A third DRep, registered after the entry boundary. */
  private static final byte[] DREP_C = Ws39SettledFixtures.filled(28, 0xC5);

  /**
   * The failing test of X10 part 2 ({@code G/patches/b094-drep-activity-followups-part2-failing-
   * test.patch}): two epochs of blocks of an earlier era reach the sink, then a first Conway block
   * in epoch 2 registers two DReps. The two earlier boundaries are not dormant epochs: the counter
   * starts at the translation.
   */
  @Test
  void theFirstConwayBlockStartsTheExpiriesEmptyAndTheEntryBoundaryIsDormant(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node node = boot(dir);
    BlockSink sink = node.sink();
    sink.applyBlock(point(0, 1), earlierEraBlock());
    sink.applyBlock(point(1, 2), earlierEraBlock());
    sink.applyBlock(
        point(ENTRY_EPOCH, 3),
        Ws58ChainFixtures.block(new byte[][] {RcaRatifyFixtures.committeeAndTwoDRepsTx()}));

    DRepActivity activity = activity(node);
    assertTrue(activity.tracked(), "the DRep expiries are tracked from the Conway translation on");
    assertEquals(
        1L,
        activity.numDormantEpochs(),
        "the Conway EPOCH of the entry boundary found no proposal: one dormant epoch");
    assertEquals(
        ENTRY_EPOCH + RcaRatifyFixtures.DREP_ACTIVITY,
        expiry(activity, RcaRatifyFixtures.DREP_A),
        "reg_drep in protocol version 9: epoch + dRepActivity, without the dormant counter");
  }

  /**
   * The follow skips the blocks of an era bean does not parse, so on the node the first block the
   * fold sees is the first Conway block. The major 9 of the translation stays in force after the
   * next boundary hands the enacted parameters forward: a {@code reg_drep} in epoch 3, with two
   * dormant epochs counted, still gets {@code epoch + dRepActivity}, and both the governance fold
   * and the RATIFY monitor's parameters are at major 9.
   */
  @Test
  void theMajorNineOfTheTranslationStaysInForceAcrossTheNextBoundary(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node node = boot(dir);
    BlockSink sink = node.sink();
    sink.applyBlock(
        point(ENTRY_EPOCH, 1),
        Ws58ChainFixtures.block(new byte[][] {RcaRatifyFixtures.committeeAndTwoDRepsTx()}));
    sink.applyBlock(
        point(ENTRY_EPOCH + 1, 2), Ws58ChainFixtures.block(new byte[][] {registerTx(DREP_C)}));

    DRepActivity activity = activity(node);
    assertTrue(activity.tracked(), "tracked from the Conway translation on");
    assertEquals(2L, activity.numDormantEpochs(), "the entry boundary and the boundary into 3");
    assertEquals(
        ENTRY_EPOCH + RcaRatifyFixtures.DREP_ACTIVITY,
        expiry(activity, RcaRatifyFixtures.DREP_A),
        "reg_drep at the entry block");
    assertEquals(
        ENTRY_EPOCH + 1 + RcaRatifyFixtures.DREP_ACTIVITY,
        expiry(activity, DREP_C),
        "reg_drep in epoch 3 at protocol version 9: no dormant epoch subtracted");
    assertEquals(
        9,
        node.wiring().governanceTracker().delegationState().enactedMajor(),
        "the governance fold's protocol major after the boundary into epoch 3");
    assertEquals(
        9L,
        Enact.protocolVersionOf(node.wiring().ratifySeed().currentPParams().get()).major(),
        "the RATIFY monitor's parameters carry the major of the Conway translation");
  }

  /**
   * The valid neighbour: a chain whose first block is a Conway block in epoch 0 starts in Conway.
   * There is no translation inside it, so nothing changes: a genesis below major 9 is not known to
   * be the Conway major, and the state stays untracked as before (the loud fallback tally).
   */
  @Test
  void aChainThatStartsInConwayIsNotTranslated(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node node = boot(dir);
    BlockSink sink = node.sink();
    sink.applyBlock(
        point(0, 1),
        Ws58ChainFixtures.block(new byte[][] {RcaRatifyFixtures.committeeAndTwoDRepsTx()}));
    sink.applyBlock(point(1, 2), Ws58ChainFixtures.block(new byte[][] {registerTx(DREP_C)}));

    assertFalse(activity(node).tracked(), "no translation, no expiry tracked");
    assertEquals(
        6L,
        Enact.protocolVersionOf(node.wiring().ratifySeed().currentPParams().get()).major(),
        "the monitor keeps the genesis major");
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static Ws56GenesisChainFixtures.Node boot(Path dir) {
    return RcaRatifyFixtures.boot(
        dir,
        RcaRatifyFixtures.sigmaWithDRepStake(1_000_000L, 1_000_000L),
        RcaRatifyFixtures.conwayGenesis(),
        RcaRatifyFixtures.shelleyGenesis(6));
  }

  private static DRepActivity activity(Ws56GenesisChainFixtures.Node node) {
    return node.wiring().governanceTracker().govState().drepActivity();
  }

  private static long expiry(DRepActivity activity, byte[] dRep) {
    return activity.expiryOf(Credential.keyHash(dRep)).orElseThrow();
  }

  private static LedgerPoint point(long epoch, long n) {
    return new LedgerPoint(epoch * RcaRatifyFixtures.EPOCH + 5 + n, Ws39SettledFixtures.hashFor(n));
  }

  /** A block of the Babbage arm ({@code [6, ...]}): an era the node folds no governance from. */
  private static byte[] earlierEraBlock() {
    return new CborWriter().writeArrayHeader(2).writeUInt(6).writeArrayHeader(0).toByteArray();
  }

  /** {@code reg_drep} of {@code drep} alone. */
  private static byte[] registerTx(byte[] drep) {
    CborWriter w = Ws58ChainFixtures.txBody(1).writeUInt(4).writeArrayHeader(1);
    w.writeArrayHeader(4).writeUInt(16);
    Ws39SettledFixtures.credential(w, drep);
    return w.writeUInt(2_000_000L).writeNull().toByteArray();
  }
}
