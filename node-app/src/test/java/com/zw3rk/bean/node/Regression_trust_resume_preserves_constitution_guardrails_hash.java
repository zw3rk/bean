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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.diagnostics.checkpoint.PulserFreezeSidecarStore;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.SpoStake;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.VoteTally.DefaultVote;
import com.zw3rk.bean.network.protocols.Point;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * TRUST-constitution (alpha.3): a TRUST resume preserves the enacted constitution's guardrails
 * hash end to end — the freeze's trailing constitution field ({@code
 * PulserFreezeSidecarCodec} arity 14) carries the verbatim anchor plus the {@code StrictMaybe}
 * guardrails hash, the envelope (format 6) stores it, and the install restores the monitor's
 * guardrails, which the RATIFY line then renders as {@code constitution=<hex>}.
 *
 * <p>Red before the prod fix (base {@code 3149964e1}): the codec only knew arities 12/13, so the
 * arity-14 payload does not decode and the install refuses it; the monitor keeps {@code null}
 * (unknown) guardrails instead of {@code H}, and the RATIFY line renders {@code
 * constitution=unknown}.
 */
final class Regression_trust_resume_preserves_constitution_guardrails_hash {

  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final long E = 5;

  /** The enacted constitution's guardrails script hash (a 28-byte script hash). */
  private static final byte[] H = filled(28, 0xC3);

  @Test
  void aTrustResumeRoundTripsTheEnactedConstitution(@TempDir Path dir) throws Exception {
    Point point = Point.at(EPOCHS.firstSlotOf(E) + 40, filled(32, 9));
    byte[] anchor = anchorBytes("https://constitution.example/guardrails", filled(32, 0xA6));
    PulserFreezeSidecarCodec.EnactedConstitution constitution =
        new PulserFreezeSidecarCodec.EnactedConstitution(anchor, Optional.of(H.clone()));
    byte[] payload =
        PulserFreezeSidecarCodec.encode(
            E, voted(), inputs(), pparams(), GovRelation.ROOT, membership(), constitution);

    RatifyMonitor source = monitor();
    assertTrue(
        source.installPulserSidecar(point, payload), "fixture: the source monitor installs it");
    byte[] exported =
        source.exportPulserSidecar(point).orElseThrow(() -> new AssertionError("a freeze exists"));
    PulserFreezeSidecarCodec.Decoded exportedDecoded =
        PulserFreezeSidecarCodec.decode(exported);
    assertNotNull(exportedDecoded, "the export is a decodable sidecar");
    assertArrayEquals(
        anchor, exportedDecoded.knownConstitution().orElseThrow().anchor(), "verbatim anchor");
    assertArrayEquals(
        H,
        exportedDecoded.knownConstitution().orElseThrow().guardrailsHash().orElseThrow(),
        "guardrails hash");

    PulserFreezeSidecarStore.write(
        dir, point, exported, Map.of(key((byte) 0xC1), Optional.of(key((byte) 0xA1))));
    byte[] loaded =
        PulserFreezeSidecarStore.load(dir, point)
            .orElseThrow(() -> new AssertionError("the format-6 envelope loads"));
    assertArrayEquals(exported, loaded, "the envelope carries the payload byte-exact");

    RatifyMonitor resumed = monitor();
    assertTrue(
        resumed.installPulserSidecar(point, loaded), "the TRUST resume installs the sidecar");
    RatifyMonitor.Guardrails guardrails = resumed.enactedChain().guardrails();
    assertNotNull(guardrails, "the resume knows the constitution");
    assertArrayEquals(H, guardrails.script().orElseThrow(), "monitor guardrails == H");
    assertEquals(
        "constitution=" + HexFormat.of().formatHex(H),
        "constitution=" + RatifyEnactShadow.guardrailsText(guardrails),
        "the RATIFY line renders constitution=<hex(H)>");
  }

  @Test
  void aConstitutionNamingNoGuardrailsResumesAsNone(@TempDir Path dir) throws Exception {
    Point point = Point.at(EPOCHS.firstSlotOf(E) + 40, filled(32, 9));
    byte[] anchor = anchorBytes("https://constitution.example/interim", filled(32, 0xB7));
    byte[] payload =
        PulserFreezeSidecarCodec.encode(
            E,
            voted(),
            inputs(),
            pparams(),
            GovRelation.ROOT,
            membership(),
            new PulserFreezeSidecarCodec.EnactedConstitution(anchor, Optional.empty()));

    RatifyMonitor source = monitor();
    assertTrue(source.installPulserSidecar(point, payload), "fixture: installs");
    byte[] exported =
        source.exportPulserSidecar(point).orElseThrow(() -> new AssertionError("a freeze exists"));
    assertEquals(
        Optional.empty(),
        PulserFreezeSidecarCodec.decode(exported)
            .knownConstitution()
            .orElseThrow()
            .guardrailsHash(),
        "a hash with no anchor is never guessed on export either");

    PulserFreezeSidecarStore.write(
        dir, point, exported, Map.of(key((byte) 0xC1), Optional.of(key((byte) 0xA1))));
    byte[] loaded =
        PulserFreezeSidecarStore.load(dir, point)
            .orElseThrow(() -> new AssertionError("the format-6 envelope loads"));

    RatifyMonitor resumed = monitor();
    assertTrue(resumed.installPulserSidecar(point, loaded), "the TRUST resume installs it");
    RatifyMonitor.Guardrails guardrails = resumed.enactedChain().guardrails();
    assertNotNull(guardrails, "none is a known answer, not unknown");
    assertEquals(Optional.empty(), guardrails.script(), "no guardrails script");
    assertEquals(
        "constitution=none",
        "constitution=" + RatifyEnactShadow.guardrailsText(guardrails),
        "the RATIFY line renders constitution=none");
  }

  @Test
  void aSidecarPredatingTheConstitutionFieldResumesAsUnknown(@TempDir Path dir) throws Exception {
    Point point = Point.at(EPOCHS.firstSlotOf(E) + 40, filled(32, 9));

    // Arity 12: no committee, no constitution.
    byte[] old12 =
        PulserFreezeSidecarCodec.encode(E, voted(), inputs(), pparams(), GovRelation.ROOT);
    assertTrue(
        PulserFreezeSidecarCodec.decode(old12).knownConstitution().isEmpty(),
        "an arity-12 payload names no constitution");
    RatifyMonitor resumed12 = monitor();
    assertTrue(
        resumed12.installPulserSidecar(point, old12), "an old sidecar still resumes the freeze");
    assertNull(resumed12.enactedChain().guardrails(), "unknown, never guessed");
    assertEquals(
        "constitution=unknown",
        "constitution=" + RatifyEnactShadow.guardrailsText(resumed12.enactedChain().guardrails()),
        "the RATIFY line renders constitution=unknown");

    // Arity 13: committee, still no constitution.
    byte[] old13 =
        PulserFreezeSidecarCodec.encode(
            E, voted(), inputs(), pparams(), GovRelation.ROOT, membership());
    assertTrue(
        PulserFreezeSidecarCodec.decode(old13).knownConstitution().isEmpty(),
        "an arity-13 payload names no constitution");
    RatifyMonitor resumed13 = monitor();
    assertTrue(
        resumed13.installPulserSidecar(point, old13), "an old sidecar still resumes the freeze");
    assertNull(resumed13.enactedChain().guardrails(), "unknown, never guessed");

    // And an export from the unknown-state monitor stays constitution-free.
    PulserFreezeSidecarStore.write(dir, point, old13, Map.of());
    byte[] loaded =
        PulserFreezeSidecarStore.load(dir, point)
            .orElseThrow(() -> new AssertionError("the envelope loads"));
    RatifyMonitor roundTripped = monitor();
    assertTrue(roundTripped.installPulserSidecar(point, loaded), "the envelope still installs");
    assertTrue(
        roundTripped
            .exportPulserSidecar(point)
            .map(PulserFreezeSidecarCodec::decode)
            .map(decoded -> decoded.knownConstitution().isEmpty())
            .orElse(false),
        "no constitution is invented on the way through");
  }

  /**
   * C1 (review round 1): the export for a settled point must carry the freeze's constitution, not
   * the monitor's live one. Two boundaries: the freeze for E names H1, then the monitor moves on
   * (the E+1 freeze names H2, as if its boundary had enacted {@code NewConstitution(H2)}). A
   * checkpoint written for the E freeze in that window must still carry H1 by VALUE — a TRUST
   * resume from it installs H1 at E, never the live H2.
   */
  @Test
  void exportForASettledPointUsesTheFreezeConstitutionNotTheLiveOne(@TempDir Path dir)
      throws Exception {
    long e2 = E + 1;
    Point pointE = Point.at(EPOCHS.firstSlotOf(E) + 40, filled(32, 9));
    Point pointE2 = Point.at(EPOCHS.firstSlotOf(e2) + 10, filled(32, 10));
    byte[] anchor1 = anchorBytes("https://constitution.example/guardrails-1", filled(32, 0xA6));
    byte[] anchor2 = anchorBytes("https://constitution.example/guardrails-2", filled(32, 0xA7));
    byte[] h2 = filled(28, 0xC4);
    byte[] payloadE =
        PulserFreezeSidecarCodec.encode(
            E,
            voted(),
            inputs(),
            pparams(),
            GovRelation.ROOT,
            membership(),
            new PulserFreezeSidecarCodec.EnactedConstitution(anchor1, Optional.of(H.clone())));
    byte[] payloadE2 =
        PulserFreezeSidecarCodec.encode(
            e2,
            voted(),
            inputs(),
            pparams(),
            GovRelation.ROOT,
            membership(),
            new PulserFreezeSidecarCodec.EnactedConstitution(anchor2, Optional.of(h2.clone())));

    RatifyMonitor source = monitor();
    assertTrue(source.installPulserSidecar(pointE, payloadE), "the E freeze installs");
    assertTrue(
        source.installPulserSidecar(pointE2, payloadE2),
        "the monitor moves on: the live constitution is now H2");

    byte[] exported =
        source.exportPulserSidecar(pointE).orElseThrow(() -> new AssertionError("an E freeze"));
    PulserFreezeSidecarCodec.Decoded decoded = PulserFreezeSidecarCodec.decode(exported);
    assertNotNull(decoded, "the export is a decodable sidecar");
    assertArrayEquals(
        anchor1,
        decoded.knownConstitution().orElseThrow().anchor(),
        "the settled export keeps the E freeze's anchor");
    assertArrayEquals(
        H,
        decoded.knownConstitution().orElseThrow().guardrailsHash().orElseThrow(),
        "the settled export keeps H1, not the live H2");

    PulserFreezeSidecarStore.write(
        dir, pointE, exported, Map.of(key((byte) 0xC1), Optional.of(key((byte) 0xA1))));
    byte[] loaded =
        PulserFreezeSidecarStore.load(dir, pointE)
            .orElseThrow(() -> new AssertionError("the format-6 envelope loads"));
    RatifyMonitor resumed = monitor();
    assertTrue(resumed.installPulserSidecar(pointE, loaded), "the TRUST resume installs it");
    assertArrayEquals(
        H,
        resumed.enactedChain().guardrails().script().orElseThrow(),
        "the resume installs H1 by value");
  }

  /**
   * Low (review round 1): a guardrails hash that is not exactly 28 bytes (upstream's {@code
   * ScriptHash}) is corrupt and refused — it would otherwise mismatch every proposal and refuse
   * valid ones.
   */
  @Test
  void guardrailsHashOfUnexpectedLengthIsRefused() {
    Point point = Point.at(EPOCHS.firstSlotOf(E) + 40, filled(32, 9));
    byte[] anchor = anchorBytes("https://constitution.example/guardrails", filled(32, 0xA6));
    byte[] good =
        PulserFreezeSidecarCodec.encode(
            E,
            voted(),
            inputs(),
            pparams(),
            GovRelation.ROOT,
            membership(),
            new PulserFreezeSidecarCodec.EnactedConstitution(anchor, Optional.of(H.clone())));
    RatifyMonitor monitor = monitor();
    assertTrue(monitor.installPulserSidecar(point, good), "fixture: installs");
    for (int n : new int[] {27, 29}) {
      byte[] payload =
          PulserFreezeSidecarCodec.encode(
              E,
              voted(),
              inputs(),
              pparams(),
              GovRelation.ROOT,
              membership(),
              new PulserFreezeSidecarCodec.EnactedConstitution(anchor, Optional.of(filled(n, 0xC3))));
      assertNull(
          PulserFreezeSidecarCodec.decode(payload),
          "a " + n + "-byte guardrails hash must not decode to a freeze");
      assertFalse(
          monitor.installPulserSidecar(point, payload), "a corrupt sidecar is refused outright");
    }
    assertArrayEquals(
        H,
        monitor.enactedChain().guardrails().script().orElseThrow(),
        "refused installs change nothing");
  }

  @Test
  void trailingBytesAfterTheConstitutionFieldAreRefused() {
    Point point = Point.at(EPOCHS.firstSlotOf(E) + 40, filled(32, 9));
    byte[] anchor = anchorBytes("https://constitution.example/guardrails", filled(32, 0xA6));
    byte[] payload =
        PulserFreezeSidecarCodec.encode(
            E,
            voted(),
            inputs(),
            pparams(),
            GovRelation.ROOT,
            membership(),
            new PulserFreezeSidecarCodec.EnactedConstitution(anchor, Optional.of(H.clone())));
    byte[] tailed = Arrays.copyOf(payload, payload.length + 1);
    tailed[payload.length] = 0x00;

    assertNull(
        PulserFreezeSidecarCodec.decode(tailed), "trailing bytes must not decode to a freeze");

    RatifyMonitor monitor = monitor();
    assertTrue(monitor.installPulserSidecar(point, payload), "fixture: installs");
    assertFalse(
        monitor.installPulserSidecar(point, tailed), "a corrupt sidecar is refused outright");
    assertArrayEquals(
        H,
        monitor.enactedChain().guardrails().script().orElseThrow(),
        "a refused install changes nothing");
  }

  private static RatifyMonitor monitor() {
    return RatifyMonitor.pointAware(
        EPOCHS,
        1L,
        GovRelation.ROOT,
        Regression_trust_resume_preserves_constitution_guardrails_hash::voted,
        () ->
            VoteDelegationState.restore(
                Map.of(
                    staker(),
                    new DRep.Credentialed(
                        Regression_trust_resume_preserves_constitution_guardrails_hash.drep())),
                Set.of(Regression_trust_resume_preserves_constitution_guardrails_hash.drep())),
        cred -> cred.equals(staker()) ? 100L : 0L,
        () -> Map.of(pool(), 100L),
        Regression_trust_resume_preserves_constitution_guardrails_hash::pparams,
        epoch ->
            new Inputs(
                new DRepStakeDistribution(Map.of()),
                cred -> false,
                List.of(),
                0L,
                new CommitteeState(
                    List.of(new CommitteeMember(Optional.of(hot()), true)),
                    Ratio.of(1, 2),
                    true,
                    true),
                id -> 1_000_000L,
                GovernanceEnactment.UNBOUNDED_TREASURY),
        (epoch, pp) -> {},
        (point, outcome) -> {});
  }

  private static Inputs inputs() {
    DRep drep = new DRep.Credentialed(key((byte) 3));
    return new Inputs(
        new DRepStakeDistribution(Map.of(drep, 1_000_000L, new DRep.Abstain(), 5L)),
        cred -> false,
        List.of(new SpoStake(pool(), 50L, DefaultVote.ABSTAIN)),
        50L,
        new CommitteeState(
            List.of(new CommitteeMember(Optional.of(hot()), true)),
            Ratio.of(1, 2),
            true,
            true),
        id -> 9L,
        7L);
  }

  private static CommitteeMembership membership() {
    return new CommitteeMembership(Map.of(key((byte) 0xC1), 3L), Ratio.of(1, 2), true);
  }

  /** Upstream's {@code Anchor = [url, dataHash]}, kept verbatim (never parsed). */
  private static byte[] anchorBytes(String url, byte[] dataHash) {
    return new CborWriter().writeArrayHeader(2).writeText(url).writeBytes(dataHash).toByteArray();
  }

  private static GovState voted() {
    Map<Voter, Vote> votes = new LinkedHashMap<>();
    votes.put(new Voter(Role.CC_HOT_KEY, hot().hash()), Vote.YES);
    votes.put(new Voter(Role.DREP_KEY, drep().hash()), Vote.YES);
    votes.put(new Voter(Role.POOL_KEY, pool().hash()), Vote.YES);
    byte[] account = new byte[29];
    account[0] = (byte) 0xE1;
    GovAction action = new GovAction.TreasuryWithdrawals(List.of(account), 1L);
    return GovState.seeded(
        Map.of(proposalId(), new ProposalProcedure(0, new byte[0], action)),
        Map.of(proposalId(), votes));
  }

  private static GovActionId proposalId() {
    byte[] tx = new byte[32];
    tx[0] = 7;
    return new GovActionId(tx, 0);
  }

  private static Credential hot() {
    return key((byte) 2);
  }

  private static Credential drep() {
    return key((byte) 3);
  }

  private static Credential pool() {
    return key((byte) 4);
  }

  private static Credential staker() {
    return key((byte) 5);
  }

  private static Credential key(byte b) {
    return Credential.keyHash(filled(28, b));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] pparams() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(10).writeUInt(0);
      } else if (i == 22) {
        w.writeArrayHeader(5);
        for (int k = 0; k < 5; k++) {
          unit(w);
        }
      } else if (i == 23) {
        w.writeArrayHeader(10);
        for (int k = 0; k < 10; k++) {
          unit(w);
        }
      } else {
        w.writeUInt(0);
      }
    }
    return w.toByteArray();
  }

  private static void unit(CborWriter w) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
  }
}
