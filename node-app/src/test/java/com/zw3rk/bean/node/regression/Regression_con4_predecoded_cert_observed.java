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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosCertVerifier;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import com.zw3rk.bean.node.leios.LeiosCertValidationException;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * CON-4: a cert block arriving through {@link EbFoldingBlockSink#applyDecoded} with a
 * <em>non-empty</em> pre-decoded endorser list folded with no certificate verdict at all — not
 * counted under MONITOR, and not rejected under ENFORCE. The gating path ({@code applyBlock})
 * observes every certificate; the pass-through path skipped it. Leios-relevant pre-decoded blocks
 * now go through {@code observeCertificate} too: MONITOR counts and folds as before, ENFORCE
 * rejects an INVALID certificate exactly as on the gating path. The monitor-default posture is
 * unchanged (owner gate C4 still required to flip it).
 */
final class Regression_con4_predecoded_cert_observed {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] pid(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n * 17 + i);
    }
    return b;
  }

  /** stakes 100, 200, 300 (total 600) — seats: 0→100, 1→200, 2→300. */
  private static LeiosCommittee committee() {
    return LeiosCommittee.select(
        List.of(new PoolStake(pid(1), 100), new PoolStake(pid(2), 200), new PoolStake(pid(3), 300)),
        1,
        1);
  }

  private static List<byte[]> keys(LeiosCommittee c) {
    List<byte[]> keys = new ArrayList<>();
    for (LeiosCommittee.Member m : c.members()) {
      keys.add(BlsVote.publicKey(BlsVote.demoVoteSecretKeyFromPoolId(m.poolId())));
    }
    return keys;
  }

  /** A quorum cert with a tampered aggregate signature: decodes, but does NOT verify. */
  private static byte[] invalidRespinCert(LeiosCommittee c, byte[] parentHash) {
    List<byte[]> sigs = new ArrayList<>();
    byte[] preimage = LeiosVoteTally.preimage(parentHash);
    for (int id : List.of(1, 2)) {
      BigInteger sk = BlsVote.demoVoteSecretKeyFromPoolId(c.member(id).orElseThrow().poolId());
      sigs.add(BlsVote.signDemoVote(sk, preimage));
    }
    byte[] agg = BlsVote.aggregateSignatures(sigs);
    agg[0] ^= 0x01; // tamper: quorum weight, broken signature
    return new LeiosCert(LeiosCert.bitfield(c.size(), List.of(1, 2)), agg).encode();
  }

  private static final class RecordingSink implements BlockSink {
    final List<LedgerPoint> applied = new ArrayList<>();
    final List<List<byte[]>> closures = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(point);
    }

    @Override
    public void applyCertifiedBlock(
        LedgerPoint point, byte[] rawBlock, List<byte[]> certifiedClosure) {
      applied.add(point);
      closures.add(certifiedClosure);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      applied.removeIf(p -> p.slot() > point.slot());
    }
  }

  /** Announcer + a CertRB carrying an INVALID certificate (tampered quorum signature). */
  private record Scenario(
      EbFoldingBlockSink sink,
      RecordingSink rec,
      SyntheticLeiosBlocks.Built announcer,
      SyntheticLeiosBlocks.Built certRb) {}

  private static Scenario scenario(boolean enforce) {
    RecordingSink rec = new RecordingSink();
    LeiosCommittee c = committee();
    List<byte[]> k = keys(c);
    byte[] announcedEb = filled(32, 0x0E);
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec,
            (slot, eb) -> Optional.empty(),
            EbFoldingBlockSink.CertVerifier.ofChecked(new LeiosCertVerifier(c, k, 3, 4)::verify));
    sink.setCertEnforce(enforce);
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 0x01),
            SyntheticLeiosBlocks.announcement(announcedEb, 1082),
            false,
            null,
            List.of());
    byte[] badCert = invalidRespinCert(c, announcer.headerHash());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2, 120, announcer.headerHash(), null, true, badCert, List.of());
    return new Scenario(sink, rec, announcer, certRb);
  }

  private static PreDecodedBlock preResolved(SyntheticLeiosBlocks.Built built, long slot) {
    // Genuinely pre-resolved: the closure is already at hand (non-empty endorser list).
    return PreDecodedBlock.reDecode(
        new LedgerPoint(slot, built.headerHash()), built.block(), List.of(new byte[] {0x11, 0x22}));
  }

  @Test
  @DisplayName("CON-4: ENFORCE rejects an invalid cert on the pre-decoded pass-through path")
  void enforceRejectsInvalidCertWithPreResolvedClosure() {
    Scenario s = scenario(true);
    s.sink.applyBlock(new LedgerPoint(100L, s.announcer.headerHash()), s.announcer.block());

    assertThrows(
        LeiosCertValidationException.class,
        () -> s.sink.applyDecoded(preResolved(s.certRb, 120L)),
        "an INVALID certificate must reject under ENFORCE on every path (pre-fix: folded)");
  }

  @Test
  @DisplayName("CON-4: MONITOR counts the invalid cert and folds as before on that path")
  void monitorCountsAndFoldsPreResolvedClosure() {
    Scenario s = scenario(false);
    s.sink.applyBlock(new LedgerPoint(100L, s.announcer.headerHash()), s.announcer.block());

    s.sink.applyDecoded(preResolved(s.certRb, 120L));

    assertEquals(
        1,
        s.sink.certObservation().localInvalidCount(),
        "the verdict is observed even when the closure was pre-resolved");
    assertTrue(s.rec.applied.size() >= 2, "MONITOR folds exactly as before the fix");
  }
}
