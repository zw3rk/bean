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
package com.zw3rk.bean.ledger.conway.governance;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovState.ProposalMeta;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.UnitInterval;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.lang.foreign.MemorySegment;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * WP-A — round-trip tests for the governance-state checkpoint serializer ({@link
 * GovStateCheckpointCodec}). This is the one genuinely-new serializer #157 needs (plan {@code
 * lode/plan/157-ledger-checkpoint-resume.md} §WP-A): no codec existed anywhere for {@link GovState}
 * (tabled proposals + votes + the byte-exact {@code GovActionState} meta) or {@link
 * VoteDelegationState} (staker→DRep delegations + the registered-DRep set).
 *
 * <p>The fixture ({@link #buildRichGov()} / {@link #buildRichDelegation()}) exercises every {@link
 * GovAction} variant (all seven discriminants, including both a present and an absent {@code
 * Optional} on every optional field), votes from every {@link Role}, all three {@link Vote} values,
 * a proposal with byte-exact {@link ProposalMeta} and one without, and every {@link DRep} target
 * variant — so a field silently dropped by the codec surfaces as a targeted assertion failure, not
 * a generic diff.
 */
final class GovStateCheckpointCodecTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static Credential script(int b) {
    return Credential.scriptHash(filled(28, b));
  }

  /** A 29-byte CIP-19 reward account (type nibble 14 = key credential, network 0). */
  private static byte[] rewardAccount(Credential keyCred) {
    byte[] acct = new byte[29];
    acct[0] = (byte) 0xE0;
    System.arraycopy(keyCred.hash(), 0, acct, 1, 28);
    return acct;
  }

  private static GovActionId gaid(int txByte, int index) {
    return new GovActionId(filled(32, txByte), index);
  }

  /**
   * A governance state tabling one proposal of every {@link GovAction} variant, votes cast from
   * every voter {@link Role} covering all three {@link Vote} values, and byte-exact {@link
   * ProposalMeta} on some (not all) proposals — built directly via {@link GovState#restore}, the
   * same "seed seam" pattern {@code LedgerStateCheckpointCodecTest#buildRich()} uses for {@link
   * com.zw3rk.bean.ledger.conway.LedgerState}.
   */
  private static GovState buildRichGov() {
    GovActionId id1 = gaid(0x01, 0); // ParameterChange — has meta, both optionals present
    GovActionId id2 = gaid(0x02, 3); // HardForkInitiation — no meta, no anchor, non-zero index
    GovActionId id3 = gaid(0x03, 0); // TreasuryWithdrawals — has meta, empty guardrail
    GovActionId id4 = gaid(0x04, 0); // NoConfidence — no prevActionId
    GovActionId id5 = gaid(0x05, 1); // UpdateCommittee
    GovActionId id6 = gaid(0x06, 0); // NewConstitution
    GovActionId id7 = gaid(0x07, 2); // InfoAction — votes but no meta

    GovAction paramChange =
        new GovAction.ParameterChange(
            Optional.empty(), filled(12, 0x21), Optional.of(filled(28, 0x22)));
    ProposalProcedure p1 =
        new ProposalProcedure(
            1_000_000L,
            rewardAccount(key(0x10)),
            paramChange,
            Optional.of(new Cert.Anchor("https://gov.example/param-change", filled(32, 0x23))));

    GovAction hardFork =
        new GovAction.HardForkInitiation(Optional.of(gaid(0x99, 0)), new ProtocolVersion(12, 0));
    ProposalProcedure p2 = new ProposalProcedure(2_000_000L, rewardAccount(key(0x11)), hardFork);

    GovAction treasury =
        new GovAction.TreasuryWithdrawals(
            List.of(rewardAccount(key(0x12)), rewardAccount(key(0x13))),
            List.of(100L, 200L),
            300L,
            Optional.empty());
    ProposalProcedure p3 =
        new ProposalProcedure(
            3_000_000L,
            rewardAccount(key(0x14)),
            treasury,
            Optional.of(new Cert.Anchor("https://gov.example/treasury", filled(32, 0x24))));

    GovAction noConfidence = new GovAction.NoConfidence(Optional.empty());
    ProposalProcedure p4 =
        new ProposalProcedure(4_000_000L, rewardAccount(key(0x15)), noConfidence);

    GovAction updateCommittee =
        new GovAction.UpdateCommittee(
            Optional.of(gaid(0x98, 1)),
            List.of(key(0x16), script(0x17)),
            List.of(
                new Governance.CommitteeMember(key(0x18), 500L),
                new Governance.CommitteeMember(script(0x19), 600L)),
            new UnitInterval(BigInteger.ONE, BigInteger.TWO));
    ProposalProcedure p5 =
        new ProposalProcedure(5_000_000L, rewardAccount(key(0x1A)), updateCommittee);

    GovAction newConstitution =
        new GovAction.NewConstitution(
            Optional.empty(),
            Optional.of(filled(28, 0x1B)),
            Optional.of(new Cert.Anchor("https://gov.example/constitution", filled(32, 0x25))));
    ProposalProcedure p6 =
        new ProposalProcedure(6_000_000L, rewardAccount(key(0x1C)), newConstitution);

    GovAction info = new GovAction.InfoAction();
    ProposalProcedure p7 = new ProposalProcedure(7_000_000L, rewardAccount(key(0x1D)), info);

    Map<GovActionId, ProposalProcedure> tabled = new LinkedHashMap<>();
    tabled.put(id1, p1);
    tabled.put(id2, p2);
    tabled.put(id3, p3);
    tabled.put(id4, p4);
    tabled.put(id5, p5);
    tabled.put(id6, p6);
    tabled.put(id7, p7);

    // Votes from every role, covering all three vote values.
    Voter ccHot = new Voter(Role.CC_HOT_KEY, filled(28, 0x31));
    Voter drepKey = new Voter(Role.DREP_KEY, filled(28, 0x32));
    Voter poolKey = new Voter(Role.POOL_KEY, filled(28, 0x33));
    Voter drepScript = new Voter(Role.DREP_SCRIPT, filled(28, 0x34));
    Voter ccScript = new Voter(Role.CC_HOT_SCRIPT, filled(28, 0x35));

    Map<GovActionId, Map<Voter, Vote>> votes = new LinkedHashMap<>();
    votes.put(id1, new LinkedHashMap<>(Map.of(ccHot, Vote.YES, drepKey, Vote.NO)));
    votes.put(id3, new LinkedHashMap<>(Map.of(poolKey, Vote.ABSTAIN, drepScript, Vote.YES)));
    votes.put(id7, new LinkedHashMap<>(Map.of(ccScript, Vote.NO)));

    // proposalMeta: only id1 and id3 carry the byte-exact GovActionState meta (a followed-block
    // tabling); the rest are meta-less (e.g. snapshot-seeded) — both branches must round-trip.
    Map<GovActionId, ProposalMeta> meta = new LinkedHashMap<>();
    meta.put(id1, new ProposalMeta(10L, 16L, filled(40, 0x41)));
    meta.put(id3, new ProposalMeta(11L, 17L, filled(50, 0x42)));

    return GovState.restore(tabled, votes, meta);
  }

  /** A vote-delegation state exercising every {@link DRep} target variant + ≥1 registered DRep. */
  private static VoteDelegationState buildRichDelegation() {
    Credential drep1 = key(0x50);
    Credential registeredOnly = script(0x51);
    Credential staker1 = key(0x60);
    Credential staker2 = key(0x61);
    Credential staker3 = key(0x62);

    Map<Credential, DRep> delegations = new LinkedHashMap<>();
    delegations.put(staker1, new DRep.Credentialed(drep1));
    delegations.put(staker2, new DRep.Abstain());
    delegations.put(staker3, new DRep.NoConfidence());

    Set<Credential> registered = new LinkedHashSet<>(Set.of(drep1, registeredOnly));

    return VoteDelegationState.restore(delegations, registered);
  }

  private static void assertOptBytesEquals(Optional<byte[]> expected, Optional<byte[]> actual) {
    assertEquals(expected.isPresent(), actual.isPresent(), "optional byte[] presence");
    expected.ifPresent(e -> assertArrayEquals(e, actual.orElseThrow(), "optional byte[] content"));
  }

  private static void assertAnchorEquals(
      Optional<Cert.Anchor> expected, Optional<Cert.Anchor> actual) {
    assertEquals(expected.isPresent(), actual.isPresent(), "anchor presence");
    if (expected.isPresent()) {
      assertEquals(expected.get().url(), actual.get().url(), "anchor url");
      assertArrayEquals(expected.get().hash(), actual.get().hash(), "anchor hash");
    }
  }

  /**
   * Field-level {@link GovAction} equality. Records with a raw {@code byte[]} component (e.g.
   * {@code protocolParamUpdate}) inherit the default record {@code equals}, which compares arrays
   * by reference — so a blind {@code assertEquals} would pass only by accident. Compare every field
   * explicitly instead.
   */
  private static void assertGovActionEquals(GovAction expected, GovAction actual) {
    switch (expected) {
      case GovAction.ParameterChange e -> {
        GovAction.ParameterChange a = assertInstanceOf(GovAction.ParameterChange.class, actual);
        assertEquals(e.prevActionId(), a.prevActionId(), "ParameterChange.prevActionId");
        assertArrayEquals(
            e.protocolParamUpdate(), a.protocolParamUpdate(), "ParameterChange.ppUpdate");
        assertOptBytesEquals(e.guardrailScriptHash(), a.guardrailScriptHash());
      }
      case GovAction.HardForkInitiation e -> {
        GovAction.HardForkInitiation a =
            assertInstanceOf(GovAction.HardForkInitiation.class, actual);
        assertEquals(e.prevActionId(), a.prevActionId(), "HardForkInitiation.prevActionId");
        assertEquals(e.protocolVersion(), a.protocolVersion(), "HardForkInitiation.pv");
      }
      case GovAction.TreasuryWithdrawals e -> {
        GovAction.TreasuryWithdrawals a =
            assertInstanceOf(GovAction.TreasuryWithdrawals.class, actual);
        assertEquals(
            e.rewardAccounts().size(), a.rewardAccounts().size(), "TreasuryWithdrawals.accounts");
        for (int i = 0; i < e.rewardAccounts().size(); i++) {
          assertArrayEquals(e.rewardAccounts().get(i), a.rewardAccounts().get(i));
        }
        assertEquals(e.coins(), a.coins(), "TreasuryWithdrawals.coins");
        assertEquals(e.totalWithdrawal(), a.totalWithdrawal(), "TreasuryWithdrawals.total");
        assertOptBytesEquals(e.guardrailScriptHash(), a.guardrailScriptHash());
      }
      case GovAction.NoConfidence e -> {
        GovAction.NoConfidence a = assertInstanceOf(GovAction.NoConfidence.class, actual);
        assertEquals(e.prevActionId(), a.prevActionId(), "NoConfidence.prevActionId");
      }
      case GovAction.UpdateCommittee e -> {
        GovAction.UpdateCommittee a = assertInstanceOf(GovAction.UpdateCommittee.class, actual);
        assertEquals(e.prevActionId(), a.prevActionId(), "UpdateCommittee.prevActionId");
        assertEquals(e.removed(), a.removed(), "UpdateCommittee.removed");
        assertEquals(e.added(), a.added(), "UpdateCommittee.added");
        assertEquals(e.quorum(), a.quorum(), "UpdateCommittee.quorum");
      }
      case GovAction.NewConstitution e -> {
        GovAction.NewConstitution a = assertInstanceOf(GovAction.NewConstitution.class, actual);
        assertEquals(e.prevActionId(), a.prevActionId(), "NewConstitution.prevActionId");
        assertOptBytesEquals(e.scriptHash(), a.scriptHash());
        assertAnchorEquals(e.anchor(), a.anchor());
      }
      case GovAction.InfoAction ignored -> assertInstanceOf(GovAction.InfoAction.class, actual);
    }
  }

  private static void assertProposalEquals(ProposalProcedure expected, ProposalProcedure actual) {
    assertEquals(expected.deposit(), actual.deposit(), "deposit");
    assertArrayEquals(expected.rewardAccount(), actual.rewardAccount(), "rewardAccount");
    assertGovActionEquals(expected.action(), actual.action());
    assertAnchorEquals(expected.anchor(), actual.anchor());
  }

  private static void assertMetaEquals(
      Optional<ProposalMeta> expected, Optional<ProposalMeta> actual) {
    assertEquals(expected.isPresent(), actual.isPresent(), "proposalMeta presence");
    if (expected.isPresent()) {
      assertEquals(expected.get().proposedIn(), actual.get().proposedIn(), "meta.proposedIn");
      assertEquals(expected.get().expiresAfter(), actual.get().expiresAfter(), "meta.expiresAfter");
      assertArrayEquals(
          expected.get().rawProcedure(), actual.get().rawProcedure(), "meta.rawProcedure");
    }
  }

  @Test
  void richStateRoundTripsThroughCborAcrossEveryQuerySurface() {
    GovState origGov = buildRichGov();
    VoteDelegationState origDeleg = buildRichDelegation();

    byte[] cbor = GovStateCheckpointCodec.encode(origGov, origDeleg);
    GovStateCheckpointCodec.GovStateCheckpoint decoded = GovStateCheckpointCodec.decode(cbor);
    GovState restoredGov = decoded.gov();
    VoteDelegationState restoredDeleg = decoded.voteDelegation();

    // Tabled proposal ids + count preserved.
    assertEquals(
        origGov.tabledProposals().keySet(), restoredGov.tabledProposals().keySet(), "tabled ids");
    assertEquals(7, restoredGov.tabledCount(), "tabled count");

    for (GovActionId id : origGov.tabledProposals().keySet()) {
      assertProposalEquals(
          origGov.proposal(id).orElseThrow(), restoredGov.proposal(id).orElseThrow());
    }

    // Votes from every role + value round-trip; Voter/Vote have content-based equals so a direct
    // map-equality assertion is sound (no raw byte[] leaks through record-default equals here).
    for (GovActionId id : origGov.tabledProposals().keySet()) {
      assertEquals(origGov.votesFor(id), restoredGov.votesFor(id), "votes for " + id);
    }

    // proposalMeta round-trips exactly, including the meta-absent ids.
    for (GovActionId id : origGov.tabledProposals().keySet()) {
      assertMetaEquals(origGov.proposalMeta(id), restoredGov.proposalMeta(id));
    }
    assertEquals(
        new HashSet<>(origGov.postSnapshotProposalIds()),
        new HashSet<>(restoredGov.postSnapshotProposalIds()),
        "postSnapshotProposalIds preserved");

    // Vote-delegation state: Credential/DRep have content-based equals, so direct map/set equality
    // is sound.
    assertEquals(origDeleg.delegations(), restoredDeleg.delegations(), "delegations map");
    assertEquals(origDeleg.registeredDReps(), restoredDeleg.registeredDReps(), "registered DReps");
  }

  @Test
  void encodeIsDeterministicAndByteExactAcrossReencode() {
    GovState origGov = buildRichGov();
    VoteDelegationState origDeleg = buildRichDelegation();
    byte[] first = GovStateCheckpointCodec.encode(origGov, origDeleg);

    GovStateCheckpointCodec.GovStateCheckpoint decoded = GovStateCheckpointCodec.decode(first);
    byte[] second = GovStateCheckpointCodec.encode(decoded.gov(), decoded.voteDelegation());

    assertArrayEquals(
        first, second, "encode is byte-identical across a decode->re-encode round-trip");
  }

  @Test
  void emptyStateRoundTripsCleanly() {
    byte[] cbor = GovStateCheckpointCodec.encode(GovState.EMPTY, VoteDelegationState.EMPTY);
    GovStateCheckpointCodec.GovStateCheckpoint decoded = GovStateCheckpointCodec.decode(cbor);

    assertEquals(0, decoded.gov().tabledCount(), "no tabled proposals");
    assertTrue(decoded.voteDelegation().delegations().isEmpty(), "no delegations");
    assertTrue(decoded.voteDelegation().registeredDReps().isEmpty(), "no registered DReps");
    assertArrayEquals(
        cbor,
        GovStateCheckpointCodec.encode(decoded.gov(), decoded.voteDelegation()),
        "empty state re-encodes identically");
  }

  @Test
  void truncatedCborFailsLoudlyRatherThanRestoringPartialState() {
    byte[] cbor = GovStateCheckpointCodec.encode(buildRichGov(), buildRichDelegation());
    byte[] truncated = Arrays.copyOf(cbor, cbor.length / 2);
    assertThrows(
        RuntimeException.class,
        () -> GovStateCheckpointCodec.decode(truncated),
        "a truncated checkpoint must not decode to a partial state");
  }

  @Test
  void trailingGarbageIsRejected() {
    byte[] cbor = GovStateCheckpointCodec.encode(GovState.EMPTY, VoteDelegationState.EMPTY);
    byte[] withTrailer = Arrays.copyOf(cbor, cbor.length + 1);
    withTrailer[cbor.length] = (byte) 0xFF;
    assertThrows(
        RuntimeException.class,
        () -> GovStateCheckpointCodec.decode(withTrailer),
        "trailing bytes after the checkpoint must be rejected");
  }

  @Test
  void wrongMagicIsRejected() {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(7).writeText("not-a-bean-gov-checkpoint").writeUInt(1);
    for (int i = 0; i < 5; i++) {
      w.writeNull();
    }
    assertThrows(
        IllegalStateException.class,
        () -> GovStateCheckpointCodec.decode(w.toByteArray()),
        "an unknown magic must be rejected");
  }

  @Test
  void wrongVersionIsRejected() {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(7).writeText("bean-gov-checkpoint").writeUInt(999);
    for (int i = 0; i < 5; i++) {
      w.writeNull();
    }
    assertThrows(
        IllegalStateException.class,
        () -> GovStateCheckpointCodec.decode(w.toByteArray()),
        "an unsupported format version must be rejected");
  }

  /**
   * T105 — a {@code 2^32} gov-action discriminant must not alias to discriminant 0 on the {@code
   * (int)} narrowing: it fails closed with {@code IllegalStateException}.
   */
  @Test
  void govActionDiscriminantAt2Pow32IsRejected() {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(1).writeUInt(0x1_0000_0000L);
    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () -> readGovAction(w.toByteArray()),
            "a 2^32 gov-action discriminant must fail closed, never decode as 0");
    assertTrue(
        refused.getMessage().contains("unknown gov_action discriminant"),
        "the refusal names the discriminant: " + refused.getMessage());
  }

  /**
   * T105 — a {@code 2^32} DRep discriminant must not alias to discriminant 0 on the {@code (int)}
   * narrowing: it fails closed with {@code IllegalStateException}.
   */
  @Test
  void drepDiscriminantAt2Pow32IsRejected() {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(1).writeUInt(0x1_0000_0000L);
    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () -> readDRep(w.toByteArray()),
            "a 2^32 DRep discriminant must fail closed, never decode as 0");
    assertTrue(
        refused.getMessage().contains("unknown drep discriminant"),
        "the refusal names the discriminant: " + refused.getMessage());
  }

  private static void readGovAction(byte[] cbor) {
    invokeReader("readGovAction", cbor);
  }

  private static void readDRep(byte[] cbor) {
    invokeReader("readDRep", cbor);
  }

  /** Invoke a private {@code (CborReader) -> ...} reader, unwrapping its failure. */
  private static void invokeReader(String method, byte[] cbor) {
    try {
      Method m = GovStateCheckpointCodec.class.getDeclaredMethod(method, CborReader.class);
      m.setAccessible(true);
      m.invoke(null, new CborReader(MemorySegment.ofArray(cbor)));
    } catch (InvocationTargetException e) {
      if (e.getCause() instanceof RuntimeException re) {
        throw re;
      }
      throw new AssertionError(e.getCause());
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }
}
