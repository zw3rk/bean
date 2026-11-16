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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.diagnostics.checkpoint.PulserFreezeSidecarStore;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.CertStateSource;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.network.protocols.Point;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * NDC-4 (committee): NDC-B11 (the resigned marker survives a TRUST resume; an older sidecar yields
 * an UNKNOWN committee) and NDC-B12 (the committee in a certificate snapshot is the one at the
 * ledger point of that snapshot).
 *
 * <p>Upstream: a {@code CommitteeMemberResigned} entry stays in {@code csCommitteeCreds} while the
 * cold credential is seated and makes any later authorisation fail with {@code
 * ConwayCommitteeHasPreviouslyResigned} (cardano-ledger {@code a8202cd7f3} {@code
 * Conway/Rules/GovCert.hs:191-196}; {@code Epoch.hs:423-427} keeps it across boundaries).
 */
final class Regression_ndc4_committee_resume_marker_and_parent_pin {

  private static final Credential COLD = Credential.keyHash(filled(28, 0xC0));
  private static final Credential HOT = Credential.keyHash(filled(28, 0xC1));
  private static final Credential HOT2 = Credential.keyHash(filled(28, 0xC2));
  private static final Point SETTLED = new Point(30L, filled(32, 0x1E));

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, filled(32, (int) slot));
  }

  // ---- tracker bodies ---------------------------------------------------------------------------

  private static CborWriter credential(CborWriter w, Credential c) {
    return w.writeArrayHeader(2).writeUInt(0).writeBytes(c.hash());
  }

  private static byte[] authorize(Credential cold, Credential hot) {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(4).writeArrayHeader(1).writeArrayHeader(3).writeUInt(14);
    credential(w, cold);
    credential(w, hot);
    return w.toByteArray();
  }

  private static byte[] resign(Credential cold) {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(4).writeArrayHeader(1).writeArrayHeader(3).writeUInt(15);
    credential(w, cold);
    return w.writeNull().toByteArray();
  }

  /** The chain: COLD authorises HOT, then resigns. */
  private static GovernanceTracker foldedTracker() {
    GovernanceTracker t = new GovernanceTracker();
    t.applyTxBody(authorize(COLD, HOT));
    t.applyTxBody(resign(COLD));
    return t;
  }

  /**
   * The chain as the governance tracker sees it at its tip (slot 20, COLD resigned), with the
   * committee at slot 10 (COLD authorised HOT) and slot 20 retained. The tracker's own
   * point-addressed history is covered by GovernanceTrackerCommitteeAtPointTest.
   */
  private static CommitteeStateSource twoPoints() {
    ConstitutionalCommitteeState authorised =
        ConstitutionalCommitteeState.of(Map.of(COLD, Optional.of(HOT)), Map.of(COLD, 500L));
    ConstitutionalCommitteeState resigned =
        ConstitutionalCommitteeState.of(Map.of(COLD, Optional.empty()), Map.of(COLD, 500L));
    return CommitteeStateSource.of(
        () -> resigned,
        p ->
            p.slot() == 10
                ? Optional.of(authorised)
                : p.slot() == 20 ? Optional.of(resigned) : Optional.empty());
  }

  private static FullNodeMain.LiveCommittee seated() {
    return new FullNodeMain.LiveCommittee(Map.of(COLD, 500L), Ratio.of(2, 3), true);
  }

  // ---- the validator side: a re-authorisation by a resigned member
  // --------------------------------

  private static Transaction reauthorisation(int seed) {
    Transaction.Input in = new Transaction.Input(filled(32, 0x41), 0);
    return new Transaction(
        filled(32, seed),
        List.of(in),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.noCredential(), Transaction.Value.ada(1_000))),
        0,
        0,
        0,
        new Certificates(0, 0, false, 0, 0, List.of(new Cert.AuthHotCommittee(COLD, HOT2))),
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        true,
        Governance.TxGovernance.EMPTY);
  }

  private static LedgerValidator admission(CertState certState) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(new Transaction.Input(filled(32, 0x41), 0), UtxoEntry.ofCoin(1_000));
    LedgerValidator validator = new LedgerValidator(utxo, new ProtocolParams(0, 0));
    validator.setProtocolMajor(10);
    validator.setCertState(certState);
    validator.setGovState(GovState.EMPTY);
    validator.enforceRegistrationRules();
    validator.requireCertState();
    return validator;
  }

  /** TRUST resume exactly as LedgerStage does it: keys from the sidecar, then the marker flag. */
  private static GovernanceTracker resumed(Path dir) {
    GovernanceTracker t = new GovernanceTracker();
    GovernanceBoot.seedCommitteeHotKeys(
        t, Optional.of(GovernanceBoot.resumedCommitteeHotKeys(dir, SETTLED)), null);
    if (!GovernanceBoot.resumedCommitteeMarkersKnown(dir, SETTLED)) {
      t.markCommitteeMarkersUnknown();
    }
    return t;
  }

  /**
   * (-) The regression: a member resigns, the node checkpoints, restarts and TRUST-resumes, and the
   * member's re-authorisation is refused with {@code CommitteeHasPreviouslyResigned}. Before the
   * sidecar stored the marker, the resumed tracker held no entry for the member and the validator
   * admitted (and the forge signed) the transaction every stock node refuses.
   */
  @Test
  void resignTrustResumeReauthoriseIsRefused(@TempDir Path dir) throws Exception {
    GovernanceTracker before = foldedTracker();
    PulserFreezeSidecarStore.write(
        dir,
        SETTLED,
        new byte[] {1},
        before.committeeHotAuthorizations(),
        before.committeeMarkersKnown());

    GovernanceTracker after = resumed(dir);
    assertEquals(Optional.empty(), after.committeeHotAuthorizations().get(COLD));
    assertTrue(after.committeeHotAuthorizations().containsKey(COLD), "an entry, not an absence");
    assertTrue(after.committeeMarkersKnown());

    CommitteeStateSource source = CommitteeStateSource.of(after, seated());
    CertState state = source.decorate(CertState.EMPTY);
    assertTrue(state.committee().isResigned(COLD));
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> admission(state).requireLevelStateRules(reauthorisation(60)));
    assertTrue(
        refused.structuredError().orElseThrow()
            instanceof ConwayApplyTxErr.CommitteeHasPreviouslyResigned,
        String.valueOf(refused.structuredError()));
  }

  /**
   * (+) The twin that the marker does not over-refuse: a member that never resigned re-authorises
   * across the same resume.
   */
  @Test
  void aMemberThatNeverResignedMayReauthoriseAfterTheResume(@TempDir Path dir) throws Exception {
    GovernanceTracker before = new GovernanceTracker();
    before.applyTxBody(authorize(COLD, HOT));
    PulserFreezeSidecarStore.write(
        dir, SETTLED, new byte[] {1}, before.committeeHotAuthorizations(), true);

    CertState state = CommitteeStateSource.of(resumed(dir), seated()).decorate(CertState.EMPTY);
    admission(state).requireLevelStateRules(reauthorisation(61));
  }

  /**
   * (+) From an older (format 4) sidecar the committee is UNKNOWN, which neither judges nor
   * refuses: the same re-authorisation is not refused, because bean cannot tell, and it claims
   * nothing. The hot keys the tracker holds stay exact for RATIFY.
   */
  @Test
  void anOlderSidecarYieldsAnUnknownCommittee(@TempDir Path dir) throws Exception {
    // What a format 4 binary wrote: present keys only, no marker, no flag.
    writeFormatFour(dir, Map.of());
    GovernanceTracker after = resumed(dir);
    assertFalse(after.committeeMarkersKnown());

    CommitteeStateSource source = CommitteeStateSource.of(after, seated());
    assertSame(ConstitutionalCommitteeState.UNKNOWN, source.current());
    CertState state = source.decorate(CertState.EMPTY);
    assertFalse(state.committee().known());
    admission(state).requireLevelStateRules(reauthorisation(62));
  }

  /** The format-4 file layout: {@code [magic, 4, slot, hash, payload, [[cold, hot], ...]]}. */
  private static void writeFormatFour(Path dir, Map<Credential, Credential> keys) throws Exception {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(6)
            .writeText("bean-pulser-freeze")
            .writeUInt(4)
            .writeInt(SETTLED.slotNo())
            .writeBytes(SETTLED.hash())
            .writeBytes(new byte[] {1})
            .writeArrayHeader(keys.size());
    for (Map.Entry<Credential, Credential> e : keys.entrySet()) {
      w.writeArrayHeader(2);
      w.writeArrayHeader(2).writeBool(e.getKey().isScript()).writeBytes(e.getKey().hash());
      w.writeArrayHeader(2).writeBool(e.getValue().isScript()).writeBytes(e.getValue().hash());
    }
    byte[] body = w.toByteArray();
    byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(body);
    byte[] out = Arrays.copyOf(body, body.length + digest.length);
    System.arraycopy(digest, 0, out, body.length, digest.length);
    java.nio.file.Files.write(PulserFreezeSidecarStore.defaultPath(dir), out);
  }

  /** A sidecar that cannot be read is not "complete": the markers read as lost. */
  @Test
  void anUnreadableSidecarReportsTheMarkersLost(@TempDir Path dir) {
    assertFalse(GovernanceBoot.resumedCommitteeMarkersKnown(dir, SETTLED));
  }

  // ---- NDC-B12
  // -----------------------------------------------------------------------------------

  /**
   * (+) The committee in a snapshot is the one at the ledger point the snapshot describes: the
   * tracker has folded the resignation at slot 20, the ledger snapshot is at slot 10, so the member
   * is still authorised in that snapshot (the live read said resigned).
   */
  @Test
  void theCommitteeIsReadAtTheParentPointOfTheSnapshot() {
    CommitteeStateSource source = twoPoints();
    CertStateSource inner = (credentials, pools) -> CertState.EMPTY;

    CertState pinned =
        source.decorateAtParent(inner, () -> point(10)).snapshot(List.of(), List.of());
    assertEquals(java.util.Set.of(HOT), pinned.committee().authorizedHot());
    assertFalse(pinned.committee().isResigned(COLD));

    CertState tip = source.decorateAtParent(inner, () -> point(20)).snapshot(List.of(), List.of());
    assertTrue(tip.committee().isResigned(COLD));

    // the live decoration is the tip, whatever the snapshot's point
    assertTrue(source.decorate(CertState.EMPTY).committee().isResigned(COLD));
  }

  /** The point must not move while the snapshot is taken; a moving point is retried. */
  @Test
  void aMovingParentPointIsRetriedUntilItIsStable() {
    CommitteeStateSource source = twoPoints();
    // reads: before/after of attempt 1 differ (20, 10), those of attempt 2 agree (10, 10)
    long[] slots = {20, 10, 10, 10};
    AtomicInteger reads = new AtomicInteger();
    CertState state =
        source
            .decorateAtParent(
                (credentials, pools) -> CertState.EMPTY,
                () -> point(slots[reads.getAndIncrement()]))
            .snapshot(List.of(), List.of());
    assertEquals(java.util.Set.of(HOT), state.committee().authorizedHot());
  }

  /**
   * (-) With no consistent point, or no retained point, the snapshot carries the FALLBACK posture
   * (NDC-B18 fix4; it was the live view): not judged, withheld at the forge, never nothing.
   */
  @Test
  void withoutAConsistentPointTheLiveViewIsUsed() {
    CommitteeStateSource source = twoPoints();
    AtomicInteger reads = new AtomicInteger();
    CertState moving =
        source
            .decorateAtParent(
                (credentials, pools) -> CertState.EMPTY, () -> point(reads.incrementAndGet()))
            .snapshot(List.of(), List.of());
    assertEquals(ConstitutionalCommitteeState.FALLBACK, moving.committee());

    CertState notRetained =
        source
            .decorateAtParent((credentials, pools) -> CertState.EMPTY, () -> point(15))
            .snapshot(List.of(), List.of());
    assertEquals(ConstitutionalCommitteeState.FALLBACK, notRetained.committee());
  }

  /** A null snapshot stays null, and an unwired source is the identity. */
  @Test
  void nullAndUnwiredAreUnchanged() {
    CommitteeStateSource source = twoPoints();
    assertNull(
        source
            .decorateAtParent((credentials, pools) -> null, () -> point(10))
            .snapshot(List.of(), List.of()));
    CertStateSource inner = (credentials, pools) -> CertState.EMPTY;
    assertSame(inner, CommitteeStateSource.UNWIRED.decorateAtParent(inner, () -> point(10)));
  }

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }
}
