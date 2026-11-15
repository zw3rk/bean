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
package com.zw3rk.bean.ledger.byron.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.byron.ByronAddress;
import com.zw3rk.bean.ledger.byron.ByronTx;
import com.zw3rk.bean.ledger.byron.ByronTxRules;
import com.zw3rk.bean.ledger.byron.ByronTxRules.Context;
import com.zw3rk.bean.ledger.byron.ByronTxRules.FeePolicy;
import com.zw3rk.bean.ledger.byron.ByronTxRules.NetworkMagicSetting;
import com.zw3rk.bean.ledger.byron.ByronTxRules.Verdict;
import com.zw3rk.bean.ledger.byron.ByronUpdates;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * HC12 (c), round 3: the Byron transaction rules judge each transaction under the parameters the
 * update system <em>adopted</em> at its block (cardano-ledger a8202cd7f3, identical at c3a0e07e89,
 * {@code eras/byron/ledger/impl/src/Cardano/Chain/Update/Validation/{Interface,Registration,
 * Voting,Endorsement}.hs}, {@code Interface/ProtocolVersionBump.hs}, {@code
 * Block/Validation.hs:362-506}, {@code Byron/API/Validation.hs:107-123}).
 *
 * <p>Before this change the rules kept every value genesis or any proposal named and abstained
 * where they disagreed: a transaction between the old and the proposed {@code maxTxSize} was
 * accepted (counted) before the proposal was adopted, where the node refuses it ({@code
 * aTransactionBetweenTheSizesIsRefusedBeforeAdoptionAndAcceptedAfter} fails there: ABSTAIN, not
 * FAIL).
 *
 * <p>The chain here: k = 2 (an epoch is 20 slots; the confirmation is stable 2k = 4 slots after it,
 * a candidate 4k = 8 slots before the epoch it is adopted in), seven genesis keys each delegating
 * to its own delegate key, {@code minThd} 0.6, so {@code upAdptThd} = floor(0.6 * 7) = 4 votes and
 * 4 endorsements.
 */
final class Regression_hc12c_byron_update_adoption {

  static final long MAGIC = 1;
  static final long K = 2;
  static final FeePolicy GENESIS_FEE = new FeePolicy(155_381L, BigInteger.valueOf(43_946_000_000L));
  static final ByronUpdates.ProtocolVersion NEXT = new ByronUpdates.ProtocolVersion(0, 1, 0);
  static final int KEYS = 7;

  // ------------------------------------------------------------------ keys and genesis

  /** A 64-byte "verification key": only its hash matters to the update system. */
  static byte[] key(int kind, int i) {
    byte[] k = new byte[64];
    k[0] = (byte) kind;
    k[1] = (byte) i;
    return k;
  }

  static byte[] genesisKey(int i) {
    return key(0x47, i);
  }

  static byte[] delegateKey(int i) {
    return key(0x44, i);
  }

  static ByronTxRules.Genesis genesis() {
    Set<String> keys = new TreeSet<>();
    Map<String, String> delegation = new LinkedHashMap<>();
    for (int i = 0; i < KEYS; i++) {
      String g = ByronUpdates.keyHash(genesisKey(i));
      keys.add(g);
      delegation.put(g, ByronUpdates.keyHash(delegateKey(i)));
    }
    ByronUpdates.Params params =
        new ByronUpdates.Params(4096, GENESIS_FEE, 100, 600_000_000_000_000L);
    return new ByronTxRules.Genesis(
        MAGIC, 4096, GENESIS_FEE, new ByronUpdates.Genesis(K, keys, delegation, params));
  }

  static Context context() {
    return new Context(genesis(), NetworkMagicSetting.REQUIRES_MAGIC);
  }

  // ------------------------------------------------------------------ blocks

  /** {@code [pv, ppu, sv, metadata, attributes, issuer, signature]} naming {@code maxTxSize}. */
  static byte[] proposal(ByronUpdates.ProtocolVersion pv, long maxTxSize, int issuer) {
    CborWriter ppu = new CborWriter().writeArrayHeader(14);
    for (int field = 0; field < 14; field++) {
      if (field == 4) {
        ppu.writeArrayHeader(1).writeUInt(maxTxSize);
      } else {
        ppu.writeArrayHeader(0);
      }
    }
    return new CborWriter()
        .writeArrayHeader(7)
        .writeArrayHeader(3)
        .writeUInt(pv.major())
        .writeUInt(pv.minor())
        .writeUInt(pv.alt())
        .writeEncoded(ppu.toByteArray())
        .writeArrayHeader(2)
        .writeText("cardano-sl")
        .writeUInt(1)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeBytes(delegateKey(issuer))
        .writeBytes(new byte[64])
        .toByteArray();
  }

  static byte[] upId(byte[] proposal) {
    return Blake2b.hash256(proposal);
  }

  /** {@code [voterVK, upId, True, signature]}. */
  static byte[] vote(int voter, byte[] upId) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeBytes(delegateKey(voter))
        .writeBytes(upId)
        .writeBool(true)
        .writeBytes(new byte[64])
        .toByteArray();
  }

  /** A delegation certificate {@code [epoch, issuerVK, delegateVK, signature]}. */
  static byte[] certificate(long epoch, byte[] issuer, byte[] delegate) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeUInt(epoch)
        .writeBytes(issuer)
        .writeBytes(delegate)
        .writeBytes(new byte[64])
        .toByteArray();
  }

  /** A main block's content beside its slot. */
  record Main(
      long epoch,
      long slot,
      int issuer,
      ByronUpdates.ProtocolVersion pv,
      byte[] proposal,
      List<byte[]> votes,
      List<byte[]> certificates,
      List<byte[]> txs) {

    static Main at(long epoch, long slot, int issuer) {
      return new Main(
          epoch,
          slot,
          issuer,
          ByronUpdates.ProtocolVersion.INITIAL,
          null,
          List.of(),
          List.of(),
          List.of());
    }

    Main endorsing(ByronUpdates.ProtocolVersion v) {
      return new Main(epoch, slot, issuer, v, proposal, votes, certificates, txs);
    }

    Main proposing(byte[] p) {
      return new Main(epoch, slot, issuer, pv, p, votes, certificates, txs);
    }

    Main voting(List<byte[]> v) {
      return new Main(epoch, slot, issuer, pv, proposal, v, certificates, txs);
    }

    Main delegating(List<byte[]> c) {
      return new Main(epoch, slot, issuer, pv, proposal, votes, c, txs);
    }

    Main carrying(byte[]... t) {
      return new Main(epoch, slot, issuer, pv, proposal, votes, certificates, List.of(t));
    }

    /** {@code [1, [header, body, extra]]} with a heavyweight signature by {@code issuer}. */
    byte[] bytes() {
      return bytes(delegateKey(issuer));
    }

    byte[] bytes(byte[] signer) {
      CborWriter w =
          new CborWriter()
              .writeArrayHeader(2)
              .writeUInt(1)
              .writeArrayHeader(3)
              .writeArrayHeader(5) // header
              .writeUInt(MAGIC)
              .writeBytes(new byte[32]) // previous hash
              .writeBytes(new byte[32]) // body proof (opaque here)
              .writeArrayHeader(4) // consensus data
              .writeArrayHeader(2)
              .writeUInt(epoch)
              .writeUInt(slot)
              .writeBytes(genesisKey(issuer))
              .writeArrayHeader(1)
              .writeUInt(1) // difficulty
              .writeArrayHeader(2)
              .writeUInt(2) // heavyweight delegation signature
              .writeArrayHeader(2)
              .writeEncoded(certificate(0, genesisKey(issuer), signer))
              .writeBytes(new byte[64])
              .writeArrayHeader(4) // extra data
              .writeArrayHeader(3)
              .writeUInt(pv.major())
              .writeUInt(pv.minor())
              .writeUInt(pv.alt())
              .writeArrayHeader(2)
              .writeText("cardano-sl")
              .writeUInt(1)
              .writeMapHeader(0)
              .writeBytes(new byte[32])
              .writeArrayHeader(4) // body
              .writeArrayHeader(txs.size());
      for (byte[] tx : txs) {
        w.writeArrayHeader(2).writeEncoded(tx).writeArrayHeader(0);
      }
      w.writeUInt(0); // ssc (opaque here)
      w.writeArrayHeader(certificates.size());
      for (byte[] c : certificates) {
        w.writeEncoded(c);
      }
      w.writeArrayHeader(2);
      if (proposal == null) {
        w.writeArrayHeader(0);
      } else {
        w.writeArrayHeader(1).writeEncoded(proposal);
      }
      w.writeArrayHeader(votes.size());
      for (byte[] v : votes) {
        w.writeEncoded(v);
      }
      return w.writeArrayHeader(1).writeMapHeader(0).toByteArray();
    }
  }

  /** {@code [0, [header, body, extra]]} for epoch {@code e}. */
  static byte[] boundary(long e) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(3)
        .writeArrayHeader(5)
        .writeUInt(MAGIC)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeUInt(e)
        .writeArrayHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .writeArrayHeader(1)
        .writeMapHeader(0)
        .toByteArray();
  }

  /** Take a whole block (boundary or main) through the context; returns its judged txs. */
  static List<Verdict> apply(Context c, byte[] block) {
    ByronUpdates.Place place = c.enterBlock(block);
    ByronTx.Body body = ByronTx.decodeBlock(block);
    List<Verdict> verdicts = new ArrayList<>();
    for (ByronTx tx : body.txs()) {
      verdicts.add(judge(c, tx));
    }
    c.leaveBlock(place, block, body.updatePayload());
    return verdicts;
  }

  /** A transaction from a known non-redeem input with a fee well above the minimum. */
  static Verdict judge(Context c, ByronTx tx) {
    List<ByronTxRules.AddressFacts> facts = new ArrayList<>();
    for (ByronTx.Output o : tx.outputs()) {
      facts.add(ByronTxRules.addressFacts(o.address()));
    }
    return ByronTxRules.judge(c, tx, facts, BigInteger.valueOf(10_000_000), false).verdict();
  }

  /** A transaction of {@code outputs} magic-1 outputs: 120 make it about 5.4 KB. */
  static byte[] txOfOutputs(int outputs) {
    byte[] magic = new CborWriter().writeUInt(MAGIC).toByteArray();
    byte[] attrs = new CborWriter().writeMapHeader(1).writeUInt(2).writeBytes(magic).toByteArray();
    byte[] address = ByronAddress.encode(new byte[28], attrs, 0);
    byte[] outRef =
        new CborWriter().writeArrayHeader(2).writeBytes(new byte[32]).writeUInt(0).toByteArray();
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(3)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeCborInCbor(outRef)
            .writeArrayHeader(outputs);
    for (int i = 0; i < outputs; i++) {
      w.writeArrayHeader(2).writeEncoded(address).writeUInt(1);
    }
    return w.writeMapHeader(0).toByteArray();
  }

  static final byte[] MID_SIZED = txOfOutputs(120);

  /**
   * Epoch 0 of a chain that adopts {@code NEXT} (maxTxSize 8192) at epoch 1: the proposal at slot
   * 1, four votes at slot 2 (confirmed there), and the endorsements of issuers 0..3 at slots 6..9
   * (the first slot at which the confirmation is stable is 2 + 4 = 6); the candidate stands at slot
   * 9, and 9 + 8 <= 20, the first slot of epoch 1.
   */
  static List<byte[]> epochZeroAdopting() {
    byte[] p = proposal(NEXT, 8192, 0);
    List<byte[]> blocks = new ArrayList<>();
    blocks.add(boundary(0));
    blocks.add(Main.at(0, 1, 0).proposing(p).bytes());
    blocks.add(
        Main.at(0, 2, 1)
            .voting(List.of(vote(0, upId(p)), vote(1, upId(p)), vote(2, upId(p)), vote(3, upId(p))))
            .bytes());
    for (int i = 0; i < 4; i++) {
      blocks.add(Main.at(0, 6 + i, i).endorsing(NEXT).bytes());
    }
    return blocks;
  }

  // ------------------------------------------------------------------ the tests

  @Test
  void proposalVotesConfirmationEndorsementsAdoptAtTheBoundary() {
    Context c = context();
    for (byte[] b : epochZeroAdopting()) {
      apply(c, b);
    }
    assertTrue(c.parametersKnown(), c.describe());
    assertEquals(4096, c.params().maxTxSize(), "not adopted within the epoch");
    assertTrue(c.adoptions().isEmpty());
    apply(c, boundary(1));
    assertEquals(8192, c.params().maxTxSize(), c.describe());
    assertEquals(1, c.adoptions().size());
    ByronUpdates.Adoption a = c.adoptions().get(0);
    assertEquals(1, a.epoch());
    assertEquals(NEXT, a.version());
    // The unnamed parameters are the adopted ones the proposal was registered against.
    assertEquals(GENESIS_FEE, c.params().txFeePolicy());
  }

  @Test
  void aTransactionBetweenTheSizesIsRefusedBeforeAdoptionAndAcceptedAfter() {
    ByronTx tx = ByronTx.decodeBlock(Main.at(0, 0, 0).carrying(MID_SIZED).bytes()).txs().get(0);
    assertTrue(tx.auxSize() > 4096 && tx.auxSize() <= 8192, "fixture: " + tx.auxSize());
    Context c = context();
    for (byte[] b : epochZeroAdopting()) {
      apply(c, b);
    }
    // The last slot of epoch 0: the candidate is known, not adopted.
    assertEquals(List.of(Verdict.FAIL), apply(c, Main.at(0, 19, 4).carrying(MID_SIZED).bytes()));
    // The first main block of epoch 1 (no boundary block between): the tick adopts first.
    assertEquals(List.of(Verdict.PASS), apply(c, Main.at(1, 0, 5).carrying(MID_SIZED).bytes()));
    // Above the new maximum: still refused.
    assertEquals(
        List.of(Verdict.FAIL), apply(c, Main.at(1, 1, 6).carrying(txOfOutputs(200)).bytes()));
  }

  @Test
  void aCandidateLessThan4kSlotsBeforeTheEpochWaitsAnEpoch() {
    // Endorsements at slots 10..13: the candidate stands at 13, 13 + 8 > 20, so epoch 1 keeps the
    // old parameters and epoch 2 (first slot 40) adopts.
    byte[] p = proposal(NEXT, 8192, 0);
    Context c = context();
    apply(c, boundary(0));
    apply(c, Main.at(0, 1, 0).proposing(p).bytes());
    apply(
        c,
        Main.at(0, 2, 1)
            .voting(List.of(vote(0, upId(p)), vote(1, upId(p)), vote(2, upId(p)), vote(3, upId(p))))
            .bytes());
    for (int i = 0; i < 4; i++) {
      apply(c, Main.at(0, 10 + i, i).endorsing(NEXT).bytes());
    }
    assertEquals(List.of(Verdict.FAIL), apply(c, Main.at(1, 0, 4).carrying(MID_SIZED).bytes()));
    assertEquals(4096, c.params().maxTxSize());
    assertEquals(List.of(Verdict.PASS), apply(c, Main.at(2, 0, 5).carrying(MID_SIZED).bytes()));
    assertEquals(2, c.adoptions().get(0).epoch());
  }

  @Test
  void endorsementsBeforeTheConfirmationIsStableDoNotCount() {
    // Confirmed at slot 2; endorsements at slots 3..5 are before 2 + 2k = 6 and are ignored, so
    // the fourth one at slot 6 is the first, and no candidate is made.
    byte[] p = proposal(NEXT, 8192, 0);
    Context c = context();
    apply(c, boundary(0));
    apply(c, Main.at(0, 1, 0).proposing(p).bytes());
    apply(
        c,
        Main.at(0, 2, 1)
            .voting(List.of(vote(0, upId(p)), vote(1, upId(p)), vote(2, upId(p)), vote(3, upId(p))))
            .bytes());
    for (int i = 0; i < 3; i++) {
      apply(c, Main.at(0, 3 + i, i).endorsing(NEXT).bytes());
    }
    apply(c, Main.at(0, 6, 3).endorsing(NEXT).bytes());
    apply(c, boundary(1));
    apply(c, boundary(2));
    assertEquals(4096, c.params().maxTxSize(), c.describe());
    assertTrue(c.adoptions().isEmpty());
  }

  @Test
  void threeVotesDoNotConfirm() {
    byte[] p = proposal(NEXT, 8192, 0);
    Context c = context();
    apply(c, boundary(0));
    apply(c, Main.at(0, 1, 0).proposing(p).bytes());
    apply(
        c,
        Main.at(0, 2, 1)
            .voting(List.of(vote(0, upId(p)), vote(1, upId(p)), vote(2, upId(p))))
            .bytes());
    for (int i = 0; i < 7; i++) {
      apply(c, Main.at(0, 6 + i, i).endorsing(NEXT).bytes());
    }
    apply(c, boundary(1));
    assertEquals(4096, c.params().maxTxSize(), c.describe());
    assertTrue(c.parametersKnown());
  }

  @Test
  void rollbackAcrossTheAdoptionBoundaryRestoresTheOldParameters() {
    Context c = context();
    List<byte[]> epochZero = epochZeroAdopting();
    // The rollback point: after the votes, before any endorsement.
    for (byte[] b : epochZero.subList(0, 3)) {
      apply(c, b);
    }
    Context point = c.copy();
    // Branch A: four endorsements, then epoch 1 adopts.
    for (byte[] b : epochZero.subList(3, epochZero.size())) {
      apply(c, b);
    }
    assertEquals(List.of(Verdict.PASS), apply(c, Main.at(1, 0, 4).carrying(MID_SIZED).bytes()));
    assertEquals(8192, c.params().maxTxSize());
    // Roll back to the point and follow branch B: three endorsements only, nothing adopted.
    Context b = point.copy();
    for (int i = 0; i < 3; i++) {
      apply(b, Main.at(0, 6 + i, i).endorsing(NEXT).bytes());
    }
    assertEquals(List.of(Verdict.FAIL), apply(b, Main.at(1, 0, 4).carrying(MID_SIZED).bytes()));
    assertEquals(4096, b.params().maxTxSize());
    assertTrue(b.adoptions().isEmpty());
    // The point itself is untouched by both branches.
    assertEquals(4096, point.params().maxTxSize());
    // And branch A replayed from the point adopts again.
    Context a = point.copy();
    for (byte[] blk : epochZero.subList(3, epochZero.size())) {
      apply(a, blk);
    }
    assertEquals(List.of(Verdict.PASS), apply(a, Main.at(1, 0, 4).carrying(MID_SIZED).bytes()));
  }

  @Test
  void aDelegationCertificateMovesTheEndorsementTo2kSlotsLater() {
    // Genesis key 3 re-delegates to a new key at slot 3 (a certificate for epoch 1; the genesis
    // certificate already holds epoch 0): active from slot 3 + 2k = 7. From then the old
    // delegate's endorsement counts for nobody and the new delegate's counts for genesis key 3.
    byte[] p = proposal(NEXT, 8192, 0);
    byte[] fresh = key(0x4E, 3);
    Context c = context();
    apply(c, boundary(0));
    apply(c, Main.at(0, 1, 0).proposing(p).bytes());
    apply(
        c,
        Main.at(0, 2, 1)
            .voting(List.of(vote(0, upId(p)), vote(1, upId(p)), vote(2, upId(p)), vote(3, upId(p))))
            .bytes());
    apply(c, Main.at(0, 3, 2).delegating(List.of(certificate(1, genesisKey(3), fresh))).bytes());
    for (int i = 0; i < 3; i++) {
      apply(c, Main.at(0, 6 + i, i).endorsing(NEXT).bytes()); // slots 6, 7, 8: keys 0..2
    }
    Context early = c.copy();
    apply(early, Main.at(0, 9, 3).endorsing(NEXT).bytes(delegateKey(3))); // old delegate: gone
    apply(early, boundary(1));
    assertEquals(4096, early.params().maxTxSize(), early.describe());
    apply(c, Main.at(0, 9, 3).endorsing(NEXT).bytes(fresh)); // the new delegate
    apply(c, boundary(1));
    assertEquals(8192, c.params().maxTxSize(), c.describe());
  }

  @Test
  void aBlockTheNodeRefusesForgetsTheParameters() {
    // A vote for a proposal that was never registered: the node refuses the block
    // (VotingProposalNotRegistered), so its state afterwards is not defined.
    Context c = context();
    apply(c, boundary(0));
    apply(c, Main.at(0, 1, 0).voting(List.of(vote(0, new byte[32]))).bytes());
    assertFalse(c.parametersKnown());
    assertTrue(c.describe().contains("VotingProposalNotRegistered"), c.describe());
    assertEquals(List.of(Verdict.ABSTAIN), apply(c, Main.at(0, 2, 1).carrying(MID_SIZED).bytes()));
  }

  @Test
  void anUnreadableHeaderForgetsTheParameters() {
    Context c = context();
    byte[] opaque =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeArrayHeader(3)
            .writeUInt(0)
            .writeArrayHeader(4)
            .writeArrayHeader(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .toByteArray();
    assertEquals(null, c.enterBlock(opaque));
    assertFalse(c.parametersKnown());
  }

  @Test
  void aProposalOfAVersionThatCannotFollowIsAnAnomaly() {
    Context c = context();
    apply(c, boundary(0));
    apply(
        c,
        Main.at(0, 1, 0)
            .proposing(proposal(new ByronUpdates.ProtocolVersion(0, 2, 0), 8192, 0))
            .bytes());
    assertFalse(c.parametersKnown());
    assertTrue(c.describe().contains("InvalidProtocolVersion"), c.describe());
  }

  @Test
  void theTimelineIsReported() {
    Context c = context();
    for (byte[] b : epochZeroAdopting()) {
      apply(c, b);
    }
    apply(c, boundary(1));
    String d = c.describe();
    assertTrue(d.contains("adopted at epoch 1 (slot 20): 0.1.0 maxTxSize=8192"), d);
    assertNotNull(c.adoptions().get(0).params());
    List<String> events = c.events();
    assertEquals(4, events.size(), events.toString());
    assertTrue(events.get(0).startsWith("slot 1 (epoch 0): proposal "), events.get(0));
    assertTrue(events.get(0).contains("registers protocol update 0.1.0"), events.get(0));
    assertTrue(events.get(1).startsWith("slot 2 (epoch 0): proposal "), events.get(1));
    assertTrue(events.get(1).endsWith("confirmed with 4 votes"), events.get(1));
    assertEquals(
        "slot 9 (epoch 0): version 0.1.0 is a candidate with 4 endorsements", events.get(2));
    assertTrue(events.get(3).startsWith("slot 20 (epoch 1): adopted 0.1.0"), events.get(3));
  }
}
