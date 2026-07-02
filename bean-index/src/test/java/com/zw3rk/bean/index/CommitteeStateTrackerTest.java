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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.CommitteeStateTracker.Member;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.UnitInterval;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The constitutional-committee fold ({@link CommitteeStateTracker}). Synthetic ground truth: the
 * seed committee, its term epochs, and each folded certificate are defined by construction, so the
 * expected committee state at every step is hand-computable and asserted without any oracle.
 */
final class CommitteeStateTrackerTest {

  private final Credential coldA = Credential.keyHash(Fixtures.hash28(0xA0));
  private final Credential coldB = Credential.keyHash(Fixtures.hash28(0xB0));
  private final Credential coldC = Credential.keyHash(Fixtures.hash28(0xC0));
  private final Credential hotA = Credential.keyHash(Fixtures.hash28(0xA1));
  private final Credential hotA2 = Credential.keyHash(Fixtures.hash28(0xA2));
  private final Credential hotB = Credential.keyHash(Fixtures.hash28(0xB1));

  /** A committee of A and B, both with term end epoch 500, quorum 2/3. */
  private CommitteeStateTracker seeded() {
    Map<Credential, Long> members = new LinkedHashMap<>();
    members.put(coldA, 500L);
    members.put(coldB, 500L);
    return new CommitteeStateTracker(members, Ratio.of(2, 3));
  }

  private static IngestBlock block(long slot, int hash, long blockNo, Cert... certs) {
    return new IngestBlock(
        Fixtures.point(slot, hash),
        blockNo,
        List.of(Fixtures.btx(Fixtures.txCerts(hash, List.of(certs)))));
  }

  /** An empty block (no certs) at which an enacted governance action is applied. */
  private static IngestBlock enactBlock(long slot, int hash, long blockNo) {
    return new IngestBlock(Fixtures.point(slot, hash), blockNo, List.of());
  }

  // -------------------------------------------------------------------- seed / positive

  @Test
  void seedExposesMembersThresholdAndStanding() {
    CommitteeStateTracker t = seeded();
    assertTrue(t.hasCommittee());
    assertEquals(2, t.memberCount());
    assertEquals(Ratio.of(2, 3), t.threshold());
    // A seeded member has not authorized a hot credential yet, so it does not count.
    assertEquals(0, t.activeCountAt(400));
    assertTrue(t.member(coldA).orElseThrow().hotCredential().isEmpty());
  }

  @Test
  void authHotAuthorizesThenRotates() {
    CommitteeStateTracker t = seeded();
    t.apply(block(100, 0x11, 1, new Cert.AuthHotCommittee(coldA, hotA)));
    Member a = t.member(coldA).orElseThrow();
    assertEquals(hotA, a.hotCredential().orElseThrow());
    assertTrue(a.activeAt(400)); // authorized + term (500) not yet expired
    assertEquals(1, t.activeCountAt(400));

    // A second auth for the same cold rotates the hot credential (supersedes the prior one).
    t.apply(block(200, 0x22, 2, new Cert.AuthHotCommittee(coldA, hotA2)));
    assertEquals(hotA2, t.member(coldA).orElseThrow().hotCredential().orElseThrow());
    assertEquals(1, t.activeCountAt(400));
  }

  @Test
  void resignClearsTheHotCredential() {
    CommitteeStateTracker t = seeded();
    t.apply(block(100, 0x11, 1, new Cert.AuthHotCommittee(coldA, hotA)));
    assertEquals(1, t.activeCountAt(400));
    // The member resigns: it stays a member but holds no counting hot credential.
    t.apply(block(200, 0x22, 2, new Cert.ResignColdCommittee(coldA)));
    Member a = t.member(coldA).orElseThrow();
    assertTrue(a.resigned());
    assertTrue(a.hotCredential().isEmpty());
    assertFalse(a.activeAt(400));
    assertEquals(0, t.activeCountAt(400));
    assertEquals(2, t.memberCount()); // still a member (until term/removal)
  }

  @Test
  void termExpiryIsEvaluatedAtQueryEpoch() {
    CommitteeStateTracker t = seeded();
    t.apply(block(100, 0x11, 1, new Cert.AuthHotCommittee(coldA, hotA)));
    Member a = t.member(coldA).orElseThrow();
    assertTrue(a.activeAt(500)); // term end epoch is inclusive
    assertFalse(a.expiredAt(500));
    assertFalse(a.activeAt(501)); // one epoch past the term end: expired
    assertTrue(a.expiredAt(501));
    assertEquals(1, t.activeCountAt(500));
    assertEquals(0, t.activeCountAt(501)); // both members expired past epoch 500
  }

  @Test
  void enactedUpdateCommitteeAddsRemovesAndSetsThreshold() {
    CommitteeStateTracker t = seeded();
    t.apply(block(100, 0x11, 1, new Cert.AuthHotCommittee(coldB, hotB)));
    // Enact: remove B, add C (term 800), set quorum 3/5.
    GovAction uc =
        new GovAction.UpdateCommittee(
            java.util.Optional.empty(),
            List.of(coldB),
            List.of(new Governance.CommitteeMember(coldC, 800L)),
            new UnitInterval(BigInteger.valueOf(3), BigInteger.valueOf(5)));
    t.apply(enactBlock(200, 0x22, 2), List.of(uc));

    assertTrue(t.hasCommittee());
    assertEquals(Ratio.of(3, 5), t.threshold());
    assertTrue(t.member(coldB).isEmpty()); // removed
    assertTrue(t.member(coldA).isPresent()); // untouched
    assertEquals(800L, t.member(coldC).orElseThrow().termEpoch()); // added, un-authorized
    assertTrue(t.member(coldC).orElseThrow().hotCredential().isEmpty());
    assertEquals(2, t.memberCount()); // A + C
  }

  @Test
  void enactedNoConfidenceDissolvesTheCommittee() {
    CommitteeStateTracker t = seeded();
    t.apply(block(100, 0x11, 1, new Cert.AuthHotCommittee(coldA, hotA)));
    GovAction nc = new GovAction.NoConfidence(java.util.Optional.empty());
    t.apply(enactBlock(200, 0x22, 2), List.of(nc));

    assertFalse(t.hasCommittee());
    assertEquals(0, t.memberCount());
    assertEquals(0, t.activeCountAt(400));
  }

  // -------------------------------------------------------------------- negative

  @Test
  void authForANonMemberColdIsIgnored() {
    CommitteeStateTracker t = seeded();
    // coldC is not a committee member: authorizing a hot credential for it must not add a member.
    t.apply(block(100, 0x11, 1, new Cert.AuthHotCommittee(coldC, hotA)));
    assertTrue(t.member(coldC).isEmpty());
    assertEquals(2, t.memberCount());
    assertEquals(0, t.activeCountAt(400));
  }

  @Test
  void resignForANonMemberColdIsIgnored() {
    CommitteeStateTracker t = seeded();
    t.apply(block(100, 0x11, 1, new Cert.ResignColdCommittee(coldC)));
    assertTrue(t.member(coldC).isEmpty());
    assertEquals(2, t.memberCount());
  }

  @Test
  void invalidTransactionsAreNotFolded() {
    CommitteeStateTracker t = seeded();
    BlockTransaction invalid =
        Fixtures.btx(
            Fixtures.txCerts(0x11, List.of(new Cert.AuthHotCommittee(coldA, hotA))),
            Fixtures.emptyWits(),
            null,
            false);
    t.apply(new IngestBlock(Fixtures.point(100, 0x11), 1, List.of(invalid)));
    // phase-2-failed tx applies no certs: coldA still holds no hot credential.
    assertTrue(t.member(coldA).orElseThrow().hotCredential().isEmpty());
    assertEquals(0, t.activeCountAt(400));
  }

  // -------------------------------------------------------------------- rollback

  @Test
  void rollbackRestoresPriorCommittee() {
    CommitteeStateTracker t = seeded();
    t.apply(block(100, 0x11, 1, new Cert.AuthHotCommittee(coldA, hotA)));
    // Block 2: A resigns and an enacted UpdateCommittee removes B + changes the quorum.
    GovAction uc =
        new GovAction.UpdateCommittee(
            java.util.Optional.empty(),
            List.of(coldB),
            List.of(),
            new UnitInterval(BigInteger.ONE, BigInteger.valueOf(2)));
    t.apply(block(200, 0x22, 2, new Cert.ResignColdCommittee(coldA)), List.of(uc));
    assertTrue(t.member(coldB).isEmpty());
    assertEquals(Ratio.of(1, 2), t.threshold());
    assertTrue(t.member(coldA).orElseThrow().resigned());

    // Roll the block-2 change off: B is back, quorum restored, A authorized (not resigned) again.
    t.rollbackTo(Fixtures.point(100, 0x11));
    assertTrue(t.member(coldB).isPresent());
    assertEquals(Ratio.of(2, 3), t.threshold());
    Member a = t.member(coldA).orElseThrow();
    assertFalse(a.resigned());
    assertEquals(hotA, a.hotCredential().orElseThrow());
    assertEquals(1, t.activeCountAt(400));
  }

  @Test
  void rollbackToOriginRestoresTheSeed() {
    CommitteeStateTracker t = seeded();
    t.apply(block(100, 0x11, 1, new Cert.AuthHotCommittee(coldA, hotA)));
    GovAction nc = new GovAction.NoConfidence(java.util.Optional.empty());
    t.apply(enactBlock(200, 0x22, 2), List.of(nc));
    assertFalse(t.hasCommittee());

    // Every folded block rolls off, restoring the seeded committee (the bootstrap baseline).
    t.rollbackToOrigin();
    assertTrue(t.hasCommittee());
    assertEquals(2, t.memberCount());
    assertEquals(Ratio.of(2, 3), t.threshold());
    assertTrue(t.member(coldA).orElseThrow().hotCredential().isEmpty()); // auth rolled off too
    assertTrue(t.tip().isEmpty());
  }
}
