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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.cbor.CborWriter;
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
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.SpoStake;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.VoteTally.DefaultVote;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * NOD30-1 — {@code PulserFreezeSidecarCodec.decode} must return {@code null} on malformed sidecars
 * instead of resuming from a corrupt image.
 *
 * <p>Four gaps: no trailing-bytes check at the end of {@code decode}, unchecked {@code (int)}
 * narrowing of the {@code GovActionId} index plus missing 32-byte {@code txId} checks in {@code
 * readId}/{@code readYes}/{@code readExpiry}, and missing {@code fields == 2} arity checks on
 * {@code Abstain}/{@code NoConfidence} ({@code readDReps}) and on cold members ({@code
 * readCommittee}). A sidecar tripping any of them must decode to {@code null} so the node rebuilds
 * the snapshot cleanly.
 */
final class Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed {

  private static final long EPOCH = 5L;
  private static final byte[] ID_TX = idTx();

  @Test
  @DisplayName("a valid sidecar round-trips through the hand-written layout")
  void validSidecarDecodes() {
    PulserFreezeSidecarCodec.Decoded decoded =
        PulserFreezeSidecarCodec.decode(
            sidecar(
                Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::relationEmpty,
                Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::drepsAbstain,
                Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::committeeCold,
                w -> yesIndex(w, 0),
                w -> expiryIndex(w, 0)));

    assertNotNull(decoded, "the hand-written valid sidecar must decode");
    assertEquals(EPOCH, decoded.epoch());
    assertEquals(7L, decoded.inputs().treasury());
    assertEquals(9L, decoded.inputs().expiresAfter().applyAsLong(proposalId()));
  }

  @Test
  @DisplayName("an encoder-built sidecar round-trips too")
  void encoderBuiltSidecarDecodes() {
    DRep drep = new DRep.Credentialed(key((byte) 3));
    Inputs inputs =
        new Inputs(
            new DRepStakeDistribution(Map.of(drep, 1_000_000L, new DRep.Abstain(), 5L)),
            cred -> false,
            List.of(new SpoStake(key((byte) 4), 50L, DefaultVote.ABSTAIN)),
            50L,
            new CommitteeState(
                List.of(new CommitteeMember(Optional.of(key((byte) 2)), true)),
                Ratio.of(1, 2),
                true,
                true),
            id -> 9L,
            7L);
    byte[] raw =
        PulserFreezeSidecarCodec.encode(
            EPOCH, voted(), inputs, new byte[] {1, 2}, GovRelation.ROOT);

    assertNotNull(PulserFreezeSidecarCodec.decode(raw), "an encoder-built sidecar must decode");
  }

  @Test
  @DisplayName("trailing bytes after the sidecar refuse the decode")
  void trailingBytesAreRefused() {
    byte[] raw =
        sidecar(
            Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::relationEmpty,
            Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::drepsAbstain,
            Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::committeeCold,
            w -> yesIndex(w, 0),
            w -> expiryIndex(w, 0));
    byte[] tailed = Arrays.copyOf(raw, raw.length + 1);
    tailed[raw.length] = 0x00;

    assertNull(
        PulserFreezeSidecarCodec.decode(tailed), "trailing bytes must not decode to a freeze");
  }

  @Test
  @DisplayName("out-of-Word16 and wide gov-action indices refuse the decode")
  void outOfRangeGovActionIndexIsRefused() {
    assertNull(
        PulserFreezeSidecarCodec.decode(sidecarWithYes(w -> yesIndex(w, 65536))),
        "a yes index of 65536 must not decode");
    assertNull(
        PulserFreezeSidecarCodec.decode(sidecarWithYes(w -> yesIndex(w, 1L << 32))),
        "a yes index of 2^32 must not alias index 0");
    assertNull(
        PulserFreezeSidecarCodec.decode(sidecarWithExpiry(w -> expiryIndex(w, 65536))),
        "an expiry index of 65536 must not decode");
    assertNull(
        PulserFreezeSidecarCodec.decode(
            sidecar(
                Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::relationBadIndex,
                Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::drepsAbstain,
                Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::committeeCold,
                w -> yesIndex(w, 0),
                w -> expiryIndex(w, 0))),
        "a relation index of 65536 must not decode");
  }

  @Test
  @DisplayName("a non-32-byte gov-action txId refuses the decode")
  void non32ByteTxIdIsRefused() {
    assertNull(
        PulserFreezeSidecarCodec.decode(
            sidecarWithYes(
                Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::yesShortTxId)),
        "a 31-byte yes txId must not decode");
    assertNull(
        PulserFreezeSidecarCodec.decode(
            sidecarWithExpiry(
                Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::expiryShortTxId)),
        "a 31-byte expiry txId must not decode");
  }

  @Test
  @DisplayName("malformed Abstain/NoConfidence arities refuse the decode")
  void malformedDRepArityIsRefused() {
    assertNull(
        PulserFreezeSidecarCodec.decode(
            sidecar(
                Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::relationEmpty,
                Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::drepsAbstainExtra,
                Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::committeeCold,
                w -> yesIndex(w, 0),
                w -> expiryIndex(w, 0))),
        "an Abstain entry with 3 fields must not decode");
    assertNull(
        PulserFreezeSidecarCodec.decode(
            sidecar(
                Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::relationEmpty,
                Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::drepsNoConfidenceExtra,
                Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::committeeCold,
                w -> yesIndex(w, 0),
                w -> expiryIndex(w, 0))),
        "a NoConfidence entry with 3 fields must not decode");
  }

  @Test
  @DisplayName("a malformed cold-committee arity refuses the decode")
  void malformedColdCommitteeArityIsRefused() {
    assertNull(
        PulserFreezeSidecarCodec.decode(
            sidecar(
                Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::relationEmpty,
                Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::drepsAbstain,
                Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::committeeColdExtra,
                w -> yesIndex(w, 0),
                w -> expiryIndex(w, 0))),
        "a cold member with 3 fields must not decode");
  }

  @Test
  @DisplayName("wide SPO defaultVote ordinal and indefinite arrays refuse the decode")
  void wideSpoDefaultVoteOrdinalAndIndefiniteArraysAreRefused() {
    // Wide defaultVote ordinal (1L << 32) must not alias DefaultVote.NONE (ordinal 0).
    CborWriter wideSpo = new CborWriter().writeArrayHeader(12);
    wideSpo.writeUInt(EPOCH);
    wideSpo.writeBytes(GovStateCheckpointCodec.encode(voted(), VoteDelegationState.EMPTY));
    wideSpo.writeBytes(new byte[] {1, 2});
    relationEmpty(wideSpo);
    drepsAbstain(wideSpo);
    wideSpo
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeBool(false)
        .writeBytes(pool().hash())
        .writeUInt(50)
        .writeUInt(1L << 32);
    wideSpo.writeUInt(50);
    committeeCold(wideSpo);
    wideSpo.writeInt(7);
    wideSpo.writeArrayHeader(0);
    yesIndex(wideSpo, 0);
    expiryIndex(wideSpo, 0);
    assertNull(
        PulserFreezeSidecarCodec.decode(wideSpo.toByteArray()),
        "a wide SPO defaultVote ordinal of 2^32 must not alias 0");

    // Indefinite array header (0x9f) on spos must not be treated as 0 elements.
    CborWriter indefSpos = new CborWriter().writeArrayHeader(12);
    indefSpos.writeUInt(EPOCH);
    indefSpos.writeBytes(GovStateCheckpointCodec.encode(voted(), VoteDelegationState.EMPTY));
    indefSpos.writeBytes(new byte[] {1, 2});
    relationEmpty(indefSpos);
    drepsAbstain(indefSpos);
    indefSpos.writeEncoded(new byte[] {(byte) 0x9f}); // 0x9f without break
    indefSpos.writeUInt(50);
    committeeCold(indefSpos);
    indefSpos.writeInt(7);
    indefSpos.writeArrayHeader(0);
    yesIndex(indefSpos, 0);
    expiryIndex(indefSpos, 0);
    assertNull(
        PulserFreezeSidecarCodec.decode(indefSpos.toByteArray()),
        "an indefinite array header on spos must not be accepted as 0 elements");
  }

  // ---- hand-written sidecar --------------------------------------------------

  /**
   * The 12-element sidecar layout with caller-supplied relation, DRep, committee, yes and expiry
   * leaves; spos/expired are empty and total/treasury fixed.
   */
  private static byte[] sidecar(
      Consumer<CborWriter> relation,
      Consumer<CborWriter> dreps,
      Consumer<CborWriter> committee,
      Consumer<CborWriter> yes,
      Consumer<CborWriter> expiry) {
    CborWriter w = new CborWriter().writeArrayHeader(12);
    w.writeUInt(EPOCH);
    w.writeBytes(GovStateCheckpointCodec.encode(voted(), VoteDelegationState.EMPTY));
    w.writeBytes(new byte[] {1, 2});
    relation.accept(w);
    dreps.accept(w);
    w.writeArrayHeader(0); // spos
    w.writeUInt(50); // totalActiveStake
    committee.accept(w);
    w.writeInt(7); // treasury
    w.writeArrayHeader(0); // expired
    yes.accept(w);
    expiry.accept(w);
    return w.toByteArray();
  }

  private static byte[] sidecarWithYes(Consumer<CborWriter> yes) {
    return sidecar(
        Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::relationEmpty,
        Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::drepsAbstain,
        Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::committeeCold,
        yes,
        w -> expiryIndex(w, 0));
  }

  private static byte[] sidecarWithExpiry(Consumer<CborWriter> expiry) {
    return sidecar(
        Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::relationEmpty,
        Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::drepsAbstain,
        Regression_nod30_1_pulser_freeze_sidecar_rejects_malformed::committeeCold,
        w -> yesIndex(w, 0),
        expiry);
  }

  private static void relationEmpty(CborWriter w) {
    w.writeArrayHeader(4);
    for (int i = 0; i < 4; i++) {
      w.writeArrayHeader(0);
    }
  }

  private static void relationBadIndex(CborWriter w) {
    w.writeArrayHeader(4);
    w.writeArrayHeader(2).writeBytes(ID_TX).writeUInt(65536);
    for (int i = 0; i < 3; i++) {
      w.writeArrayHeader(0);
    }
  }

  private static void drepsAbstain(CborWriter w) {
    w.writeArrayHeader(1);
    w.writeArrayHeader(2).writeUInt(1).writeUInt(5);
  }

  private static void drepsAbstainExtra(CborWriter w) {
    w.writeArrayHeader(1);
    w.writeArrayHeader(3).writeUInt(1).writeUInt(5).writeUInt(6);
  }

  private static void drepsNoConfidenceExtra(CborWriter w) {
    w.writeArrayHeader(1);
    w.writeArrayHeader(3).writeUInt(2).writeUInt(5).writeUInt(6);
  }

  private static void committeeCold(CborWriter w) {
    w.writeArrayHeader(5);
    w.writeArrayHeader(1);
    w.writeArrayHeader(2).writeBool(false).writeBool(true);
    w.writeInteger(BigInteger.ONE).writeInteger(BigInteger.TWO);
    w.writeBool(true).writeBool(true);
  }

  private static void committeeColdExtra(CborWriter w) {
    w.writeArrayHeader(5);
    w.writeArrayHeader(1);
    w.writeArrayHeader(3).writeBool(false).writeBool(true).writeUInt(0);
    w.writeInteger(BigInteger.ONE).writeInteger(BigInteger.TWO);
    w.writeBool(true).writeBool(true);
  }

  private static void yesIndex(CborWriter w, long index) {
    w.writeArrayHeader(1);
    w.writeArrayHeader(3).writeBytes(ID_TX).writeUInt(index).writeBool(true);
  }

  private static void yesShortTxId(CborWriter w) {
    w.writeArrayHeader(1);
    w.writeArrayHeader(3).writeBytes(new byte[31]).writeUInt(0).writeBool(true);
  }

  private static void expiryIndex(CborWriter w, long index) {
    w.writeArrayHeader(1);
    w.writeArrayHeader(3).writeBytes(ID_TX).writeUInt(index).writeInt(9);
  }

  private static void expiryShortTxId(CborWriter w) {
    w.writeArrayHeader(1);
    w.writeArrayHeader(3).writeBytes(new byte[31]).writeUInt(0).writeInt(9);
  }

  // ---- gov fixture (mirrors Regression_ws30_pulser_sidecar) -------------------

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
    return new GovActionId(ID_TX, 0);
  }

  private static byte[] idTx() {
    byte[] tx = new byte[32];
    tx[0] = 7;
    return tx;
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

  private static Credential key(byte b) {
    return Credential.keyHash(filled(28, b));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
