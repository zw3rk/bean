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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.node.BlockValidator;
import com.zw3rk.bean.node.StatefulValidationWiring;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * WS39 (brief: "resume: the gov checkpoint's major"). A TRUST resume restores the live governance
 * tracker from the checkpoint, whose format-2 blob records the enacted major the writing run had
 * reached at the settled point. The boot then seeded the SERVED major over it ({@code
 * StatefulValidationWiring.java:176-181}), and on TRUST the served pparams are still the
 * snapshot's, which can name an older major. The settled pair must be seeded exactly like the live
 * one, so both take the checkpoint's major.
 *
 * <p>(−) TRUST with a checkpoint at major 10 and served pparams at 9 must stay at 10. (+) A
 * snapshot boot still seeds the served major.
 */
final class Regression_ws39_trust_resume_keeps_the_checkpoint_drep_major {

  private static final Credential STAKER = key(0x11);
  private static final Credential D1 = key(0x21);

  @Test
  void aTrustResumeKeepsTheMajorTheGovCheckpointRecorded() {
    GovernanceTracker restored = restoredAtMajor(VoteDelegationState.POST_BOOTSTRAP_MAJOR);

    wire(restored, true);

    assertEquals(
        VoteDelegationState.POST_BOOTSTRAP_MAJOR,
        restored.delegationState().enactedMajor(),
        "the checkpoint's major, not the snapshot's served one");
    // Folded under 10: a vote re-delegation leaves D1's set (Conway/Rules/Deleg.hs:372-373).
    restored.applyTxBody(voteDelegTx(STAKER, key(0x22)));
    assertFalse(restored.delegationState().delegatorsOf(D1).contains(STAKER));
  }

  @Test
  void aSnapshotBootSeedsTheServedMajor() {
    GovernanceTracker seeded = restoredAtMajor(VoteDelegationState.POST_BOOTSTRAP_MAJOR);

    wire(seeded, false);

    assertEquals(
        VoteDelegationState.CONWAY_GENESIS_MAJOR,
        seeded.delegationState().enactedMajor(),
        "without a resume the served pparams are the source, as before");
  }

  private static void wire(GovernanceTracker tracker, boolean resumed) {
    ProtocolParams pp = new ProtocolParams(0, 0);
    StatefulValidationWiring.wireGovernanceValidation(
        new Mempool(new HashMap<>(), pp, -1, 1 << 20),
        new BlockValidator(new HashMap<>(), pp, -1, true),
        tracker,
        new SnapshotNodeQueryState(pparamsAtMajor(9), null, stubReader(), true),
        resumed);
  }

  /** A tracker restored from a format-2 gov checkpoint: S → D1, D1 registered, major {@code m}. */
  private static GovernanceTracker restoredAtMajor(int m) {
    VoteDelegationState vote =
        VoteDelegationState.restore(
            Map.of(STAKER, new DRep.Credentialed(D1)),
            Set.of(D1, key(0x22)),
            Map.of(D1, Set.of(STAKER)),
            m);
    GovStateCheckpointCodec.GovStateCheckpoint ckpt =
        GovStateCheckpointCodec.decode(GovStateCheckpointCodec.encode(GovState.EMPTY, vote));
    return new GovernanceTracker(ckpt.gov(), ckpt.voteDelegation());
  }

  /** A served Conway pparams array whose protocol version (idx 12) is {@code [major, 0]}. */
  private static byte[] pparamsAtMajor(int major) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(major).writeUInt(0);
      } else {
        w.writeUInt(0);
      }
    }
    return w.toByteArray();
  }

  private static byte[] voteDelegTx(Credential staker, Credential drep) {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(4).writeArrayHeader(1).writeArrayHeader(3).writeUInt(9);
    w.writeArrayHeader(2).writeUInt(0).writeBytes(staker.hash());
    w.writeArrayHeader(2).writeUInt(0).writeBytes(drep.hash());
    return w.toByteArray();
  }

  private static ChainReader stubReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  private static Credential key(int b) {
    byte[] h = new byte[28];
    Arrays.fill(h, (byte) b);
    return Credential.keyHash(h);
  }
}
