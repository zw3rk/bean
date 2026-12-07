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

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * WS74 (WS65 follow-up, finding 1): a block on the live path is judged under the protocol major of
 * ITS epoch, not the major the live tip had before the block was applied.
 *
 * <p>Upstream ticks the ledger to the block's slot before BBODY: an epoch boundary (and a hard fork
 * it enacts) takes effect for the FIRST block of the new epoch (cardano-ledger {@code a8202cd7f3},
 * {@code Shelley/Rules/Tick.hs} runs NEWEPOCH before the block body). bean's live check ran before
 * the block was applied, and the enact sinks that move the served major fire on {@code applyBlock}
 * ({@code GovernanceEnactor.applyBlock}, {@code RatifyMonitor.applyBlock}), so the crossing block
 * was judged under the previous epoch's major on three production paths: the single-peer follow
 * ({@code NodeFollower.adoptDecodedBlock} → {@link BlockValidator#check}), the multi-peer forward
 * extension ({@link BlockValidator#judgeBranchFromLiveTip}) and the async MONITOR hand-off ({@code
 * BlockValidator.captureParentFork}). The fork path ({@code forkForEpoch}) already resolved the
 * major per epoch (L-A4r); the live paths now use the same resolution.
 *
 * <p>The observable rule is {@link MonitoredRule#WITHDRAWALS_DELEGATED}: upstream binds it for
 * majors 10 and 11 only ({@code LedgerValidator.requireWithdrawalsDelegated}), and since WS65 it is
 * enforced on the block path by default — so judging under the wrong major either rejects a block
 * the network accepts (crossing into 12) or accepts one it rejects (crossing into 10).
 */
final class Regression_ws74_live_block_judged_under_its_epochs_major {

  private static final long EPOCH_LENGTH = 100;
  private static final long TIP_EPOCH = 5;
  private static final long NEXT_EPOCH = TIP_EPOCH + 1;
  private static final ProtocolParams PARAMS = new ProtocolParams(0, 0);
  private static final Credential KEY = Credential.keyHash(filled(28, 0x11));
  private static final long FUNDED = 10_000_000L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** Spends {@code in} and withdraws 0 from {@code KEY}'s reward account, never DRep-delegated. */
  private static ConwayBlockBody block(int id, Transaction.Input in) {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(KEY.hash(), 0, rewardAccount, 1, 28);
    Transaction tx =
        new Transaction(
            filled(32, id),
            List.of(in),
            List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(FUNDED))),
            0,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(), null, 0),
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(new Transaction.Withdrawal(rewardAccount, 0)));
    return new ConwayBlockBody(
        List.of(
            new ConwayBlockBody.BlockTransaction(
                tx, filled(20, 0), new WitnessSet(List.of()), filled(10, 0), null, true)));
  }

  /** {@link #KEY} registered with a 0 balance, which a 0 withdrawal drains exactly. */
  private static RewardAccountView zeroBalanceAccount() {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        Set<Credential> queried = new LinkedHashSet<>();
        Map<Credential, Long> resolved = new HashMap<>();
        for (Credential c : credentials) {
          if (c != null) {
            queried.add(c);
            if (KEY.equals(c)) {
              resolved.put(c, 0L);
            }
          }
        }
        return new Accounts(queried, resolved, 1L);
      }

      @Override
      public long accountsVersion() {
        return 1L;
      }
    };
  }

  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0x01), 0);

  /** A live validator whose tip is in {@link #TIP_EPOCH} under {@code liveMajor}. */
  private static BlockValidator live(AtomicInteger liveMajor, boolean epochMapWired) {
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    view.put(SPENT, UtxoEntry.ofCoin(FUNDED));
    BlockValidator v = new BlockValidator(view, PARAMS, -1, true);
    v.setRewardAccounts(zeroBalanceAccount());
    v.setDRepDelegations(c -> false);
    v.setEnactedProtocolMajor(liveMajor::get);
    if (epochMapWired) {
      v.setEpochOfSlot(slot -> slot / EPOCH_LENGTH);
    }
    return v;
  }

  private static long slotIn(long epoch) {
    return epoch * EPOCH_LENGTH + 7;
  }

  /**
   * (−) The first block of a Dijkstra epoch the snapshot already decided (L-A4r-AHEAD schedule,
   * {@code GovernanceBoot.scheduleSnapshotNextEpoch}) is judged under 12, where the Conway-only
   * rule is gone. Judged under the live tip's 10 it was a false REJECT of a valid block.
   */
  @Test
  void theCrossingBlockIntoDijkstraIsJudgedUnderTwelve() {
    BlockValidator v = live(new AtomicInteger(10), true);
    v.scheduleProtocolParams(NEXT_EPOCH, PARAMS, 12);

    assertTrue(v.check(slotIn(NEXT_EPOCH), filled(32, 0x70), block(0x61, SPENT)));
  }

  /**
   * (−) The first block of an epoch that enacts major 10 is judged under 10, so the rule binds. It
   * used to be judged under the live 9, which accepted a block the network rejects.
   */
  @Test
  void theCrossingBlockIntoTenIsJudgedUnderTen() {
    BlockValidator v = live(new AtomicInteger(9), true);
    v.scheduleProtocolParams(NEXT_EPOCH, PARAMS, 10);

    assertThrows(
        ValidationException.class,
        () -> v.check(slotIn(NEXT_EPOCH), filled(32, 0x71), block(0x62, SPENT)));
    assertEquals(MonitoredRule.WITHDRAWALS_DELEGATED.name(), v.lastRejectionCause().orElseThrow());
  }

  /**
   * (−) After the tip crossed a recorded hard fork 9 → 10, a block of the EARLIER epoch (a rollback
   * across the boundary re-applies it) is judged under 9, the major of its own epoch.
   */
  @Test
  void aBlockOfTheEpochBeforeARecordedHardForkIsJudgedUnderItsOwnMajor() {
    AtomicInteger liveMajor = new AtomicInteger(9);
    BlockValidator v = live(liveMajor, true);
    v.refreshProtocolParams(NEXT_EPOCH, PARAMS, 10); // the enact sink at the crossing
    liveMajor.set(10); // and the served pparams it moved

    assertTrue(v.check(slotIn(TIP_EPOCH), filled(32, 0x72), block(0x63, SPENT)));
  }

  /** (−) The multi-peer forward extension judges the crossing block under its epoch's major. */
  @Test
  void theForwardExtensionJudgesTheCrossingBlockUnderItsEpochsMajor() {
    BlockValidator v = live(new AtomicInteger(10), true);
    v.scheduleProtocolParams(NEXT_EPOCH, PARAMS, 12);

    BlockValidator.BranchJudgement judged =
        v.judgeBranchFromLiveTip(
            List.of(new BlockValidator.BranchBlock(slotIn(NEXT_EPOCH), block(0x64, SPENT))));

    assertEquals(List.of(), judged.phase1());
  }

  /**
   * (−) The async MONITOR worker judges later, off-thread, on a fork captured at hand-off. The
   * capture pins the rules of the parent's epoch AND of the next one, so a crossing block in the
   * handed-off branch is judged under its own epoch's major.
   */
  @Test
  void theMonitorCaptureJudgesTheCrossingBlockUnderItsEpochsMajor() {
    BlockValidator v = live(new AtomicInteger(10), true);
    v.scheduleProtocolParams(NEXT_EPOCH, PARAMS, 12);

    BlockValidator pinned =
        v.captureParentFork(new LedgerPoint(slotIn(TIP_EPOCH), filled(32, 0x0A)));

    BlockValidator.BranchJudgement judged =
        pinned.judgeBranchFromLiveTip(
            List.of(new BlockValidator.BranchBlock(slotIn(NEXT_EPOCH), block(0x65, SPENT))));
    assertEquals(List.of(), judged.phase1());
  }

  /**
   * AD3 (+): a chunk whose last block is two boundaries past the parent has the rules of that third
   * epoch pinned too, so its block there is judged under its own major (12), not the live 10.
   */
  @Test
  void ad3AChunkCrossingTwoBoundariesPinsTheThirdEpochsRules() {
    BlockValidator v = live(new AtomicInteger(10), true);
    v.scheduleProtocolParams(NEXT_EPOCH, PARAMS, 10);
    v.scheduleProtocolParams(NEXT_EPOCH + 1, PARAMS, 12);

    BlockValidator pinned =
        v.captureParentFork(
            new LedgerPoint(slotIn(TIP_EPOCH), filled(32, 0x0A)), slotIn(NEXT_EPOCH + 1));

    assertTrue(
        pinned.judgeBranchFromLiveTip(
                List.of(
                    new BlockValidator.BranchBlock(
                        slotIn(NEXT_EPOCH + 1), block(0x66, SPENT))))
            .phase1()
            .isEmpty());
  }

  /**
   * AD3 (-, regression): without the last slot the capture keeps the two-epoch pin, so the third
   * epoch falls back to the live rules (major 10 binds the withdrawal rule): the unchanged
   * single-argument behaviour.
   */
  @Test
  void ad3TheSingleArgumentCaptureStillPinsTwoEpochs() {
    BlockValidator v = live(new AtomicInteger(10), true);
    v.scheduleProtocolParams(NEXT_EPOCH, PARAMS, 10);
    v.scheduleProtocolParams(NEXT_EPOCH + 1, PARAMS, 12);

    BlockValidator pinned =
        v.captureParentFork(new LedgerPoint(slotIn(TIP_EPOCH), filled(32, 0x0A)));

    assertFalse(
        pinned.judgeBranchFromLiveTip(
                List.of(
                    new BlockValidator.BranchBlock(
                        slotIn(NEXT_EPOCH + 1), block(0x67, SPENT))))
            .phase1()
            .isEmpty());
  }

  /** (+) A block in the tip's own epoch is judged under the live major, as before. */
  @Test
  void aBlockInTheTipsEpochIsJudgedUnderTheLiveMajor() {
    BlockValidator v = live(new AtomicInteger(10), true);
    v.scheduleProtocolParams(NEXT_EPOCH, PARAMS, 12);

    assertThrows(
        ValidationException.class,
        () -> v.check(slotIn(TIP_EPOCH), filled(32, 0x73), block(0x66, SPENT)));
    assertEquals(MonitoredRule.WITHDRAWALS_DELEGATED.name(), v.lastRejectionCause().orElseThrow());
  }

  /** (+) With nothing known about the next epoch its first block keeps the live major. */
  @Test
  void withNoScheduleTheNextEpochKeepsTheLiveMajor() {
    BlockValidator v = live(new AtomicInteger(10), true);

    assertThrows(
        ValidationException.class,
        () -> v.check(slotIn(NEXT_EPOCH), filled(32, 0x74), block(0x67, SPENT)));
  }

  /** (+) Without an epoch map (an unnamed network) every block keeps the live major. */
  @Test
  void withoutAnEpochMapEveryBlockKeepsTheLiveMajor() {
    BlockValidator v = live(new AtomicInteger(10), false);
    v.scheduleProtocolParams(NEXT_EPOCH, PARAMS, 12);

    assertThrows(
        ValidationException.class,
        () -> v.check(slotIn(NEXT_EPOCH), filled(32, 0x75), block(0x68, SPENT)));
  }
}
