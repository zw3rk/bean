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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * Task #20 — the projection-side hook: the {@link LedgerAccountingProjection} threads the per-epoch
 * decentralisation {@code d} (from a {@link DecentralisationSchedule}) into the reward calc at each
 * boundary, and applies pre-Conway MIR certs through its existing {@code applyStakeCerts} fold.
 * Both assertions are hand-computable ground truth (see {@code SyntheticDecentralisationRewardTest}
 * / {@code MoveInstantaneousRewardsTest} in ledger-conway for the arithmetic).
 */
final class LedgerAccountingProjectionDecentralisationMirTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final long EPOCH = 100;
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final long RESERVES = 1_000_000_000L;
  private static final LongUnaryOperator EPOCH_OF = slot -> slot / EPOCH;
  private static final byte[] POOL_A = filled(28, 0xAA);
  private static final String POOL_A_HEX = HEX.formatHex(POOL_A);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  /** A ledger seeded for a boundary reward calc: one registered pool, no delegators, one block. */
  private static LedgerState rewardLedger(Ratio genesisD) {
    LedgerState ls = new LedgerState();
    ls.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new PoolRegistration(
                    POOL_A,
                    filled(32, 0xBA),
                    new PoolParameters(
                        1_000L, 340L, Ratio.of(1, 50), key(0x91), List.of(key(0x77))))),
            List.of()));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 300L);
    ls.seedPots(new Pots(0L, RESERVES, 0L));
    ls.seedRewardParams(
        new RewardParams(Ratio.of(1, 10), Ratio.of(1, 5), Ratio.ZERO, 1L, genesisD));
    ls.seedBlocksPrevEpoch(Map.of(POOL_A_HEX, 1L)); // one block last epoch (nesBprev)
    return ls;
  }

  private static ConwayBlockBody.BlockTransaction btx(Transaction tx, byte[] body) {
    return new ConwayBlockBody.BlockTransaction(
        tx, body, new WitnessSet(List.of()), new byte[0], null, true);
  }

  private static IngestBlock issuerBlock(long slot, int hash, long blockNo, byte[] issuer) {
    return new IngestBlock(
        new IndexPoint(slot, filled(32, hash)), blockNo, List.of(), 9, 0, issuer);
  }

  @Test
  void threadsThePerEpochDIntoTheBoundaryRewardUpdate() {
    // Genesis d = 1.0 (frozen) but a schedule setting epoch 300 → d = 0. The boundary 300→301
    // reward
    // update must use d = 0 (deltaTreasury = 4e6), not the frozen d = 1.0 (which would give 2e7).
    LedgerState ls = rewardLedger(Ratio.ONE);
    TreeMap<Long, Ratio> steps = new TreeMap<>();
    steps.put(300L, Ratio.ZERO);
    LedgerAccountingProjection p =
        new LedgerAccountingProjection(ls, EPOCH_OF, MAX_SUPPLY, 8, 20L, EPOCH)
            .withDecentralisationSchedule(DecentralisationSchedule.ofSteps(steps));

    p.apply(issuerBlock(30_000, 0xA1, 1, POOL_A)); // epoch 300
    p.apply(issuerBlock(30_100, 0xB1, 2, POOL_A)); // epoch 301 — crosses the boundary
    assertEquals(301L, p.currentEpoch(), "boundary crossed");
    assertEquals(
        4_000_000L,
        p.pots().orElseThrow().treasury(),
        "treasury reflects the d = 0 reward (not the frozen d = 1.0's 2e7)");
  }

  @Test
  void withoutAScheduleTheFrozenGenesisDIsUsedUnchanged() {
    // The negative case: no schedule ⇒ the seeded genesis d = 1.0 is used (η capped ⇒ 2e7).
    LedgerState ls = rewardLedger(Ratio.ONE);
    LedgerAccountingProjection p =
        new LedgerAccountingProjection(ls, EPOCH_OF, MAX_SUPPLY, 8, 20L, EPOCH);

    p.apply(issuerBlock(30_000, 0xA1, 1, POOL_A));
    p.apply(issuerBlock(30_100, 0xB1, 2, POOL_A));
    assertEquals(
        20_000_000L,
        p.pots().orElseThrow().treasury(),
        "unchanged behaviour: the frozen genesis d = 1.0 drains the full expansion");
  }

  /**
   * {@code {4: [[6,[0,{[0,cred]: delta}]]]}} — a tx body carrying one reserves→rewards MIR cert.
   */
  private static byte[] mirBody(Credential cred, long delta) {
    CborWriter w = new CborWriter();
    w.writeMapHeader(1); // tx body map
    w.writeUInt(4); // key 4 = certificates
    w.writeArrayHeader(1);
    w.writeArrayHeader(2);
    w.writeUInt(6); // tag 6 = MIR
    w.writeArrayHeader(2);
    w.writeUInt(0); // pot 0 = reserves
    w.writeMapHeader(1);
    w.writeArrayHeader(2); // stake_credential
    w.writeUInt(cred.isScript() ? 1 : 0);
    w.writeBytes(cred.hash());
    w.writeInt(delta);
    return w.toByteArray();
  }

  @Test
  void appliesMirCertsThroughTheFold() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 300L);
    ls.seedPots(new Pots(0L, 500_000L, 0L));
    LedgerAccountingProjection p = new LedgerAccountingProjection(ls, EPOCH_OF, MAX_SUPPLY, 8);

    Transaction tx = new Transaction(filled(32, 0xD0), List.of(), List.of(), 0L);
    IngestBlock b =
        new IngestBlock(
            new IndexPoint(30_000, filled(32, 0xC1)),
            1,
            List.of(btx(tx, mirBody(key(0xAA), 9_000L))));
    p.apply(b);

    assertEquals(491_000L, p.pots().orElseThrow().reserves(), "reserves less the 9,000 MIR");
    assertEquals(9_000L, p.rewardBalanceOf(key(0xAA)), "the MIR credited the reward account");

    // A rollback undoes the MIR via the engine's native journal (setPots/mergeReward are
    // journaled).
    p.rollbackTo(new IndexPoint(29_999, filled(32, 0xC0)));
    assertEquals(500_000L, p.pots().orElseThrow().reserves(), "reserves restored by rollback");
    assertEquals(0L, p.rewardBalanceOf(key(0xAA)), "reward credit reverted by rollback");
  }
}
