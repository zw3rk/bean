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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.DelegationCerts.TxDelegations;
import com.zw3rk.bean.ledger.conway.DelegationCerts.VoteDelegation;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Increment 3a of the governance/pparam-enactment milestone: decoding a tx body's vote-delegation
 * and DRep-lifecycle certificates (the stake→DRep bindings that increment 3b folds into a DRep
 * stake distribution). Vectors are built to the upstream Conway CDDL ({@code
 * eras/conway/impl/cddl/data/conway.cddl}): {@code credential = [0, addr_keyhash // 1,
 * script_hash]} and {@code drep = [0, addr_keyhash // 1, script_hash // 2 // 3]}.
 */
final class DelegationCertsTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static CborReader reader(byte[] b) {
    return new CborReader(MemorySegment.ofArray(b));
  }

  /** credential = [type, hash] (0 = key, 1 = script). */
  private static void cred(CborWriter w, int type, byte[] hash) {
    w.writeArrayHeader(2).writeUInt(type).writeBytes(hash);
  }

  /** drep key-hash = [0, hash]. */
  private static void drepKey(CborWriter w, byte[] hash) {
    w.writeArrayHeader(2).writeUInt(0).writeBytes(hash);
  }

  @Test
  void decodesVoteDelegation() {
    // certificates = [ (9, stake_credential, drep) ]
    byte[] staker = filled(28, 0x11);
    byte[] dRep = filled(28, 0x22);
    CborWriter w = new CborWriter().writeArrayHeader(1).writeArrayHeader(3).writeUInt(9);
    cred(w, 0, staker);
    drepKey(w, dRep);

    TxDelegations d = DelegationCerts.decodeCertificates(reader(w.toByteArray()));
    assertEquals(1, d.voteDelegations().size());
    VoteDelegation vd = d.voteDelegations().get(0);
    assertEquals(Credential.keyHash(staker), vd.staker());
    var c = assertInstanceOf(DRep.Credentialed.class, vd.target());
    assertEquals(Credential.keyHash(dRep), c.credential());
  }

  @Test
  void decodesStakeVoteDelegationWithScriptDRep() {
    // (10, stake_credential, pool_keyhash, drep) — pool is skipped; drep is a script credential.
    byte[] staker = filled(28, 0x33);
    byte[] pool = filled(28, 0x44);
    byte[] dRepScript = filled(28, 0x55);
    CborWriter w = new CborWriter().writeArrayHeader(1).writeArrayHeader(4).writeUInt(10);
    cred(w, 1, staker); // script stake credential
    w.writeBytes(pool);
    w.writeArrayHeader(2).writeUInt(1).writeBytes(dRepScript); // drep = [1, script_hash]

    TxDelegations d = DelegationCerts.decodeCertificates(reader(w.toByteArray()));
    assertEquals(1, d.voteDelegations().size());
    VoteDelegation vd = d.voteDelegations().get(0);
    assertEquals(Credential.scriptHash(staker), vd.staker());
    var c = assertInstanceOf(DRep.Credentialed.class, vd.target());
    assertEquals(Credential.scriptHash(dRepScript), c.credential());
  }

  @Test
  void decodesRegDelegationsWithTrailingDeposit() {
    // (12, stake_credential, drep, coin) and (13, stake_credential, pool_keyhash, drep, coin):
    // the trailing deposit must be consumed without disturbing the next cert.
    byte[] s12 = filled(28, 0x61);
    byte[] d12 = filled(28, 0x62);
    byte[] s13 = filled(28, 0x71);
    byte[] pool = filled(28, 0x72);
    byte[] d13 = filled(28, 0x73);
    CborWriter w = new CborWriter().writeArrayHeader(2);
    w.writeArrayHeader(4).writeUInt(12);
    cred(w, 0, s12);
    drepKey(w, d12);
    w.writeUInt(2_000_000L); // coin
    w.writeArrayHeader(5).writeUInt(13);
    cred(w, 0, s13);
    w.writeBytes(pool);
    drepKey(w, d13);
    w.writeUInt(2_000_000L); // coin

    TxDelegations d = DelegationCerts.decodeCertificates(reader(w.toByteArray()));
    assertEquals(2, d.voteDelegations().size());
    assertEquals(Credential.keyHash(s12), d.voteDelegations().get(0).staker());
    assertEquals(Credential.keyHash(s13), d.voteDelegations().get(1).staker());
    assertEquals(
        Credential.keyHash(d13),
        assertInstanceOf(DRep.Credentialed.class, d.voteDelegations().get(1).target())
            .credential());
  }

  @Test
  void decodesAbstainAndNoConfidenceTargets() {
    // drep = [2] (abstain) and drep = [3] (no_confidence) — one-element arrays.
    CborWriter w = new CborWriter().writeArrayHeader(2);
    w.writeArrayHeader(3).writeUInt(9);
    cred(w, 0, filled(28, 0x81));
    w.writeArrayHeader(1).writeUInt(2); // abstain
    w.writeArrayHeader(3).writeUInt(9);
    cred(w, 0, filled(28, 0x82));
    w.writeArrayHeader(1).writeUInt(3); // no_confidence

    TxDelegations d = DelegationCerts.decodeCertificates(reader(w.toByteArray()));
    assertEquals(2, d.voteDelegations().size());
    assertInstanceOf(DRep.Abstain.class, d.voteDelegations().get(0).target());
    assertInstanceOf(DRep.NoConfidence.class, d.voteDelegations().get(1).target());
  }

  @Test
  void decodesDRepRegistrationAndUnregistration() {
    // (16, drep_credential, coin, anchor/nil) and (17, drep_credential, coin).
    byte[] reg = filled(28, 0x91);
    byte[] unreg = filled(28, 0x92);
    CborWriter w = new CborWriter().writeArrayHeader(2);
    w.writeArrayHeader(4).writeUInt(16);
    cred(w, 0, reg);
    w.writeUInt(500_000_000L); // deposit
    w.writeNull(); // anchor/nil
    w.writeArrayHeader(3).writeUInt(17);
    cred(w, 1, unreg); // script DRep
    w.writeUInt(500_000_000L); // refund

    TxDelegations d = DelegationCerts.decodeCertificates(reader(w.toByteArray()));
    assertEquals(java.util.List.of(Credential.keyHash(reg)), d.dRepRegistrations());
    assertEquals(java.util.List.of(Credential.scriptHash(unreg)), d.dRepUnregistrations());
    assertTrue(d.voteDelegations().isEmpty());
  }

  @Test
  void skipsUnrelatedCertsAndAdvancesReader() {
    // A stake_registration (0) and a pool_retirement (4) flank a vote_deleg (9): the unrelated
    // certs must be consumed without misaligning the reader.
    byte[] staker = filled(28, 0xA1);
    byte[] dRep = filled(28, 0xA2);
    CborWriter w = new CborWriter().writeArrayHeader(3);
    w.writeArrayHeader(2).writeUInt(0); // stake_registration [0, credential]
    cred(w, 0, filled(28, 0xA0));
    w.writeArrayHeader(3).writeUInt(9); // the vote_deleg we care about
    cred(w, 0, staker);
    drepKey(w, dRep);
    w.writeArrayHeader(3)
        .writeUInt(4)
        .writeBytes(filled(28, 0xA3))
        .writeUInt(42); // pool_retirement

    TxDelegations d = DelegationCerts.decodeCertificates(reader(w.toByteArray()));
    assertEquals(1, d.voteDelegations().size());
    assertEquals(Credential.keyHash(staker), d.voteDelegations().get(0).staker());
  }

  @Test
  void fromTxBodyExtractsCertsAndSkipsOtherKeys() {
    // transaction_body { 0: inputs, 2: fee, 4: certificates }
    byte[] staker = filled(28, 0xB1);
    byte[] dRep = filled(28, 0xB2);
    CborWriter w =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs
            .writeUInt(2)
            .writeUInt(170_000L) // fee
            .writeUInt(4)
            .writeArrayHeader(1)
            .writeArrayHeader(3)
            .writeUInt(9);
    cred(w, 0, staker);
    drepKey(w, dRep);

    TxDelegations d = DelegationCerts.fromTxBody(w.toByteArray());
    assertEquals(1, d.voteDelegations().size());
    assertEquals(Credential.keyHash(staker), d.voteDelegations().get(0).staker());
  }

  @Test
  void resignCommitteeColdRetainsTheAnchorCanonically() {
    // (15, cold, anchor) once definite and once header-first, through fromTxBody (which
    // normalises first): both retain the canonical 82 url hash form cardano-ledger re-emits.
    // A null anchor resigns with no entry. On the old trailing-skip code both retained nothing.
    byte[] hash = filled(32, 0xD1);
    byte[] canonical =
        new CborWriter().writeArrayHeader(2).writeText("https:").writeBytes(hash).toByteArray();
    byte[] headerFirst =
        concat(
            new byte[] {(byte) 0x9F, (byte) 0xFF},
            new CborWriter().writeText("https:").toByteArray(),
            new CborWriter().writeBytes(hash).toByteArray());

    TxDelegations d = DelegationCerts.fromTxBody(bodyWithCommitteeAnchors(canonical));
    assertEquals(2, d.committeeCerts().size(), "resignation + null resignation");
    assertArrayEquals(
        canonical,
        d.committeeCerts().get(0).anchorCbor().orElseThrow(),
        "definite anchor retained canonically");
    assertTrue(
        d.committeeCerts().get(1).anchorCbor().isEmpty(), "null anchor resigns with no entry");
    assertArrayEquals(
        canonical,
        DelegationCerts.fromTxBody(bodyWithCommitteeAnchors(headerFirst))
            .committeeCerts()
            .get(0)
            .anchorCbor()
            .orElseThrow(),
        "header-first anchor canonicalises to the same bytes");
  }

  /** A tx body {@code {4: [(15, cold, anchorItem), (15, cold, null)]}} with raw anchor bytes. */
  private static byte[] bodyWithCommitteeAnchors(byte[] anchorItem) {
    byte[] cold = filled(28, 0xD0);
    CborWriter w = new CborWriter().writeMapHeader(1);
    w.writeUInt(4).writeArrayHeader(2);
    w.writeArrayHeader(3).writeUInt(15);
    cred(w, 0, cold);
    w.writeEncoded(anchorItem);
    w.writeArrayHeader(3).writeUInt(15);
    cred(w, 0, cold);
    w.writeNull();
    return w.toByteArray();
  }

  private static byte[] concat(byte[]... parts) {
    int n = 0;
    for (byte[] p : parts) {
      n += p.length;
    }
    byte[] out = new byte[n];
    int at = 0;
    for (byte[] p : parts) {
      System.arraycopy(p, 0, out, at, p.length);
      at += p.length;
    }
    return out;
  }

  @Test
  void emptyTxBodyHasNoDelegations() {
    byte[] body = new CborWriter().writeMapHeader(1).writeUInt(0).writeArrayHeader(0).toByteArray();
    assertTrue(DelegationCerts.fromTxBody(body).isEmpty());
  }

  @Test
  void rejectsUnknownDRepTag() {
    CborWriter w = new CborWriter().writeArrayHeader(1).writeArrayHeader(3).writeUInt(9);
    cred(w, 0, filled(28, 0xC1));
    w.writeArrayHeader(1).writeUInt(9); // drep tag 9 is not defined
    assertThrows(
        IllegalStateException.class,
        () -> DelegationCerts.decodeCertificates(reader(w.toByteArray())));
  }
}
