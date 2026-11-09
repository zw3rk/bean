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
package com.zw3rk.bean.ledger.conway.api;

import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.bytes;
import static com.zw3rk.bean.ledger.conway.api.ProjectionGovernanceChain.credentialed;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * ZD5 and ZD38, the two ways the LED12-1 one-shot snapshot {@code RatifyState} verdict was lost.
 *
 * <p>ZD5: {@code LedgerAccountingGovernanceState.apply} rebuilt the state through the constructor
 * that sets the one-shot to null, so a snapshot-seeded state that folded any transaction before its
 * first boundary re-tallied that boundary with live inputs and diverged from the chain. ZD38: the
 * snapshot seed caught every {@code RuntimeException} of the RatifyState decode, so a malformed one
 * was swallowed the same way. Only a RatifyState the snapshot does not carry (CBOR null) may fall
 * back to the pulser tally.
 *
 * <p>The snapshot is the one of {@code Regression_led12_1_...}: epoch 42, the chain enacted
 * {@code ACTION} at the boundary into 42, and a re-tally with the live committee would reject it.
 */
final class Regression_zd5_zd38_snapshot_ratify_verdict_is_kept_and_not_swallowed {

  private static final Comparator<Credential> BY_HASH =
      Comparator.comparing(Credential::hash, Arrays::compareUnsigned);

  private enum Ratify {
    VALID,
    ABSENT,
    TOO_SHORT
  }

  private static final long SNAPSHOT_EPOCH = 42L;
  private static final long TIP_SLOT = 50_000L;
  private static final byte[] TIP_HASH = bytes(32, 0x73);

  private static final byte[] POOL = bytes(28, 0x61);
  private static final byte[] POOL_VRF = bytes(32, 0x62);
  private static final Credential POOL_REWARD_ACCOUNT = Credential.keyHash(bytes(28, 0x63));
  private static final Credential STAKER = Credential.keyHash(bytes(28, 0x71));
  private static final Credential COLD = Credential.keyHash(bytes(28, 0x51));
  private static final Credential HOT_OLD = Credential.keyHash(bytes(28, 0x52));
  private static final Credential HOT_NEW = Credential.keyHash(bytes(28, 0x53));

  private static final byte[] ACTION_TX = bytes(32, 0xA1);
  private static final GovActionId ACTION = new GovActionId(ACTION_TX, 0);
  private static final long WITHDRAWAL = 1_000L;
  private static final long TREASURY = 10_000_000L;
  private static final long PROPOSAL_DEPOSIT = 2_000_000L;

  // ---- ZD5 ---------------------------------------------------------------------------------

  /** (−) A transaction folded before the first boundary leaves the adopted verdict in place. */
  @Test
  void aFoldedTransactionKeepsTheSnapshotVerdictForTheFirstBoundary() {
    LedgerAccountingSnapshotSeed.Seeded seed =
        LedgerAccountingSnapshotSeed.fromSnapshot(snapshot(Ratify.VALID), List.of());
    LedgerAccountingGovernanceState folded =
        seed.governanceState()
            .apply(
                bytes(32, 0xB1),
                Governance.TxGovernance.EMPTY,
                DelegationCerts.TxDelegations.EMPTY,
                LedgerStateEventProjection.Events.EMPTY,
                SNAPSHOT_EPOCH,
                20L,
                6L);
    LedgerState ledger = seed.ledger();
    ledger.seedPots(new Pots(TREASURY, 45_000_000_000_000_000L - TREASURY, 0L));

    LedgerAccountingGovernanceState.Boundary boundary =
        folded.enact(ledger, protocol(), SNAPSHOT_EPOCH + 1, false);

    assertEquals(
        List.of(ACTION),
        boundary.enacted(),
        "the first boundary still adopts what DRComplete recorded, not a live re-tally");
  }

  /** (+) The one-shot is consumed by the boundary: the next one tallies the fresh pulser. */
  @Test
  void theVerdictIsConsumedByTheFirstBoundaryNotByAFold() {
    LedgerAccountingSnapshotSeed.Seeded seed =
        LedgerAccountingSnapshotSeed.fromSnapshot(snapshot(Ratify.VALID), List.of());
    LedgerAccountingGovernanceState folded =
        seed.governanceState()
            .apply(
                bytes(32, 0xB1),
                Governance.TxGovernance.EMPTY,
                DelegationCerts.TxDelegations.EMPTY,
                LedgerStateEventProjection.Events.EMPTY,
                SNAPSHOT_EPOCH,
                20L,
                6L);
    LedgerState ledger = seed.ledger();
    ledger.seedPots(new Pots(TREASURY, 45_000_000_000_000_000L - TREASURY, 0L));
    LedgerAccountingGovernanceState.Boundary first =
        folded.enact(ledger, protocol(), SNAPSHOT_EPOCH + 1, false);

    LedgerAccountingGovernanceState.Boundary second =
        first.state().enact(ledger, protocol(), SNAPSHOT_EPOCH + 2, false);

    assertTrue(second.enacted().isEmpty(), "nothing is left to enact");
  }

  // ---- ZD38 --------------------------------------------------------------------------------

  /** (−) A RatifyState that is present and malformed fails the seed. */
  @Test
  void aMalformedRatifyStateFailsTheSeed() {
    byte[] malformed = snapshot(Ratify.TOO_SHORT);
    assertThrows(
        RuntimeException.class,
        () -> LedgerAccountingSnapshotSeed.fromSnapshot(malformed, List.of()));
  }

  /** (+) A snapshot that carries no RatifyState (CBOR null) still seeds, by pulser tally. */
  @Test
  void anAbsentRatifyStateStillSeeds() {
    byte[] absent = snapshot(Ratify.ABSENT);
    assertDoesNotThrow(() -> LedgerAccountingSnapshotSeed.fromSnapshot(absent, List.of()));
  }

  /** (+) A well-formed one seeds. */
  @Test
  void aWellFormedRatifyStateSeeds() {
    byte[] valid = snapshot(Ratify.VALID);
    assertDoesNotThrow(() -> LedgerAccountingSnapshotSeed.fromSnapshot(valid, List.of()));
  }

  // ---- hand-built snapshot (as Regression_led12_1_...) ---------------------------------------

  private static byte[] snapshot(Ratify ratify) {
    byte[] actionState = govActionState();
    byte[] pparams = protocol();
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(1L);
    w.writeArrayHeader(2);
    w.writeArrayHeader(1).writeArrayHeader(2);
    w.writeArrayHeader(3).writeUInt(0L).writeUInt(0L).writeUInt(0L);
    w.writeArrayHeader(2).writeUInt(2L).writeArrayHeader(2).writeUInt(0L);
    w.writeArrayHeader(6).writeUInt(SNAPSHOT_EPOCH);
    w.writeMapHeader(1).writeBytes(POOL).writeUInt(3L);
    w.writeMapHeader(1).writeBytes(POOL).writeUInt(4L);
    w.writeArrayHeader(3);
    w.writeArrayHeader(2).writeUInt(TREASURY).writeUInt(45_000_000_000_000_000L - TREASURY);
    w.writeArrayHeader(2).writeArrayHeader(3);
    w.writeArrayHeader(3).writeMapHeader(0);
    w.writeMapHeader(1);
    w.writeEncoded(credentialed(COLD));
    w.writeArrayHeader(2).writeUInt(0L).writeEncoded(credentialed(HOT_NEW));
    w.writeUInt(0L);
    w.writeArrayHeader(2).writeMapHeader(0).writeMapHeader(1).writeBytes(POOL);
    w.writeArrayHeader(8).writeBytes(POOL_VRF).writeUInt(0L).writeUInt(0L);
    writeRatio(w, 0L, 1L);
    w.writeEncoded(credentialed(POOL_REWARD_ACCOUNT));
    w.writeArrayHeader(0).writeArrayHeader(0).writeNull();
    w.writeArrayHeader(1).writeMapHeader(1);
    w.writeEncoded(credentialed(STAKER));
    w.writeArrayHeader(4).writeUInt(0L).writeUInt(2_000_000L).writeBytes(POOL).writeNull();
    w.writeArrayHeader(6).writeMapHeader(0).writeUInt(0L).writeUInt(0L);
    w.writeEncoded(govState(actionState, pparams, ratify));
    w.writeMapHeader(0).writeUInt(0L);
    w.writeArrayHeader(4);
    for (int index = 0; index < 3; index++) {
      writeStakeSnapshot(w);
    }
    w.writeUInt(0L);
    w.writeArrayHeader(0);
    w.writeArrayHeader(2).writeMapHeader(1).writeBytes(POOL).writeArrayHeader(3);
    writeRatio(w, 1L, 1L);
    w.writeUInt(9L).writeBytes(POOL_VRF).writeUInt(9L);
    w.writeArrayHeader(2).writeArrayHeader(1).writeArrayHeader(2).writeUInt(6L);
    w.writeArrayHeader(3).writeUInt(TIP_SLOT).writeBytes(TIP_HASH).writeUInt(0L);
    w.writeUInt(0L);
    return w.toByteArray();
  }

  private static byte[] govState(byte[] actionState, byte[] pparams, Ratify ratify) {
    CborWriter w = new CborWriter().writeArrayHeader(7);
    w.writeArrayHeader(2).writeArrayHeader(4);
    for (int root = 0; root < 4; root++) {
      w.writeArrayHeader(0);
    }
    w.writeArrayHeader(1).writeEncoded(actionState);
    w.writeArrayHeader(1).writeArrayHeader(2);
    w.writeMapHeader(1);
    w.writeEncoded(credentialed(COLD)).writeUInt(100L);
    writeRatio(w, 1L, 2L);
    w.writeNull();
    w.writeEncoded(pparams).writeEncoded(pparams);
    w.writeNull();
    w.writeArrayHeader(2);
    w.writeArrayHeader(4).writeArrayHeader(1).writeEncoded(actionState);
    w.writeMapHeader(0).writeMapHeader(0).writeMapHeader(0);
    switch (ratify) {
      case ABSENT -> w.writeNull();
      case TOO_SHORT -> {
        // [enactState, enacted, expired]: the `delayed` flag is missing.
        w.writeArrayHeader(3);
        writeEnactState(w, pparams);
        w.writeArrayHeader(4);
        for (int root = 0; root < 4; root++) {
          w.writeArrayHeader(0);
        }
        w.writeArrayHeader(1).writeEncoded(actionState);
        w.writeArrayHeader(0);
      }
      case VALID -> {
        w.writeArrayHeader(4);
        writeEnactState(w, pparams);
        w.writeArrayHeader(4);
        for (int root = 0; root < 4; root++) {
          w.writeArrayHeader(0);
        }
        w.writeArrayHeader(1).writeEncoded(actionState);
        w.writeArrayHeader(0);
        w.writeBool(false);
      }
    }
    return w.toByteArray();
  }

  private static void writeEnactState(CborWriter w, byte[] pparams) {
    w.writeArrayHeader(7)
        .writeNull()
        .writeNull()
        .writeEncoded(pparams)
        .writeNull()
        .writeUInt(1_000L)
        .writeMapHeader(0);
  }

  private static byte[] govActionState() {
    CborWriter w = new CborWriter().writeArrayHeader(7);
    w.writeArrayHeader(2).writeBytes(ACTION_TX).writeUInt(0L);
    w.writeMapHeader(1);
    w.writeEncoded(credentialed(HOT_OLD)).writeUInt(1L);
    w.writeMapHeader(0);
    w.writeMapHeader(0);
    w.writeArrayHeader(4).writeUInt(PROPOSAL_DEPOSIT).writeBytes(rewardAccount());
    w.writeArrayHeader(3).writeUInt(2L);
    w.writeMapHeader(1).writeBytes(rewardAccount()).writeUInt(WITHDRAWAL);
    w.writeNull();
    w.writeNull();
    w.writeUInt(SNAPSHOT_EPOCH);
    w.writeUInt(100L);
    return w.toByteArray();
  }

  private static byte[] rewardAccount() {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    Arrays.fill(a, 1, 29, (byte) 0x77);
    return a;
  }

  private static byte[] protocol() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int index = 0; index < 31; index++) {
      if (index == 6) {
        w.writeUInt(500_000_000L);
      } else if (index == 8) {
        w.writeUInt(500L);
      } else if (index == 9 || index == 10 || index == 11 || index == 30) {
        writeRatio(w, index == 10 ? 3L : 0L, 1000L);
      } else if (index == 12) {
        w.writeArrayHeader(2).writeUInt(10L).writeUInt(0L);
      } else if (index == 15) {
        w.writeMapHeader(0);
      } else if (index == 16) {
        w.writeArrayHeader(2);
        writeRatio(w, 1L, 10L);
        writeRatio(w, 1L, 10L);
      } else if (index == 17 || index == 18) {
        w.writeArrayHeader(2).writeUInt(1L).writeUInt(1L);
      } else if (index == 22 || index == 23) {
        int thresholds = index == 22 ? 5 : 10;
        w.writeArrayHeader(thresholds);
        for (int threshold = 0; threshold < thresholds; threshold++) {
          writeRatio(w, 1L, 2L);
        }
      } else if (index == 24) {
        w.writeUInt(1L);
      } else {
        w.writeUInt(index);
      }
    }
    return w.toByteArray();
  }

  private static Map<Credential, Long> stakes() {
    Map<Credential, Long> stakes = new TreeMap<>(BY_HASH);
    stakes.put(STAKER, 9L);
    return stakes;
  }

  private static void writeStakeSnapshot(CborWriter w) {
    Map<Credential, Long> stakes = stakes();
    w.writeArrayHeader(2).writeMapHeader(stakes.size());
    stakes.forEach(
        (staker, stake) -> {
          w.writeEncoded(credentialed(staker));
          w.writeArrayHeader(2).writeUInt(stake).writeBytes(POOL);
        });
    w.writeMapHeader(1).writeBytes(POOL).writeArrayHeader(10);
    w.writeUInt(0L).writeUInt(0L).writeArrayHeader(0).writeUInt(0L).writeBytes(POOL_VRF);
    w.writeUInt(0L).writeUInt(0L);
    writeRatio(w, 0L, 1L);
    w.writeUInt(0L).writeEncoded(credentialed(POOL_REWARD_ACCOUNT));
  }

  private static void writeRatio(CborWriter w, long numerator, long denominator) {
    w.writeTag(30L).writeArrayHeader(2).writeUInt(numerator).writeUInt(denominator);
  }
}
