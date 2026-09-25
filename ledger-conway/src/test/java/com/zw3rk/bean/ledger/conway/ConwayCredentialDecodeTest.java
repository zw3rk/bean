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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A-HIGH-12: {@code credential = [0, addr_keyhash // 1, script_hash]} is decoded with an
 * <b>exact</b> type tag and an <b>exact</b> arity, at every Conway site.
 *
 * <p>Upstream decodes it with {@code decodeRecordSum "Credential"} (cardano-ledger {@code
 * Credential.hs}), whose branch list ends in {@code k -> Plain.invalidKey k} and whose {@code
 * matchSize} requires the declared array length to equal the 2 items the branch consumed. So
 * cardano-node fails the <em>whole</em> transaction decode on {@code [2, h]} and on any arity but
 * 2. bean discarded the array header and mapped every tag {@code != 1} to a key-hash: {@code [2,
 * h]} was admitted as a key credential (and routed into the required-key witnesses) and a 3-element
 * {@code [0, h, x]} left {@code x} for the certificate-level drain to eat, silently mis-parsing the
 * rest of the certificate stream. Reachable from an ordinary mainnet stake certificate.
 *
 * <p>All six sites — {@code ConwayTx}, {@code DelegationCerts}, {@code StakeDelegationCerts},
 * {@code Governance}, {@code SnapshotGovStateLoader}, {@code SnapshotLoader} — now share {@link
 * ConwayCbor#readCredential}, which the first block of tests pins directly; the later blocks pin
 * the wire-reachable sites through their public decoders.
 */
final class ConwayCredentialDecodeTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static CborReader reader(byte[] b) {
    return new CborReader(MemorySegment.ofArray(b));
  }

  // ---- the shared decoder ----------------------------------------------------------------------

  @Test
  void acceptsKeyAndScriptTypeTags() {
    byte[] hash = filled(28, 0x11);
    byte[] key = new CborWriter().writeArrayHeader(2).writeUInt(0).writeBytes(hash).toByteArray();
    byte[] script =
        new CborWriter().writeArrayHeader(2).writeUInt(1).writeBytes(hash).toByteArray();

    assertEquals(Credential.keyHash(hash), ConwayCbor.readCredential(reader(key)), "[0, h] = key");
    assertEquals(
        Credential.scriptHash(hash), ConwayCbor.readCredential(reader(script)), "[1, h] = script");
  }

  @Test
  void rejectsTypeTagTwo() {
    // The defect's simplest witness: [2, h] used to decode as a KEY credential.
    byte[] cbor =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeBytes(filled(28, 0x22))
            .toByteArray();
    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> ConwayCbor.readCredential(reader(cbor)));
    assertTrue(e.getMessage().contains("unknown credential type 2"), e.getMessage());
  }

  @Test
  void rejectsTypeTagAtTheTopOfTheUnsignedRange() {
    // uint64 0xFFFFFFFFFFFFFFFF: upstream's decodeWord reads it and then hits invalidKey. bean's
    // readUInt reports it as a negative long, so the reject message must print it unsigned.
    byte[] cbor =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(-1L) // written unsigned: 0x1B FF FF FF FF FF FF FF FF
            .writeBytes(filled(28, 0x33))
            .toByteArray();
    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> ConwayCbor.readCredential(reader(cbor)));
    assertTrue(
        e.getMessage().contains("unknown credential type 18446744073709551615"), e.getMessage());
  }

  @Test
  void rejectsThreeElementCredential() {
    // [0, h, junk]: matchSize fails upstream. bean used to leave `junk` on the stream for the
    // certificate-level drain, mis-parsing the rest of the certificate.
    byte[] cbor =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(0)
            .writeBytes(filled(28, 0x44))
            .writeUInt(7)
            .toByteArray();
    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> ConwayCbor.readCredential(reader(cbor)));
    assertTrue(e.getMessage().contains("2-element array, got 3"), e.getMessage());
  }

  @Test
  void rejectsOneElementCredential() {
    // [0] — the hash read consumes whatever follows, and the arity check then rejects.
    byte[] cbor =
        new CborWriter()
            .writeArrayHeader(1)
            .writeUInt(0)
            .writeBytes(filled(28, 0x55)) // the next data item, not part of the credential
            .toByteArray();
    assertThrows(IllegalStateException.class, () -> ConwayCbor.readCredential(reader(cbor)));
  }

  @Test
  void acceptsTheIndefiniteLengthForm() {
    // Upstream's decodeListLenOrIndef takes the indefinite form and then requires the break, so
    // rejecting it would be over-strict.
    byte[] hash = filled(28, 0x66);
    byte[] cbor =
        new CborWriter()
            .beginIndefiniteArray()
            .writeUInt(1)
            .writeBytes(hash)
            .writeBreak()
            .toByteArray();
    assertEquals(Credential.scriptHash(hash), ConwayCbor.readCredential(reader(cbor)));
  }

  @Test
  void rejectsIndefiniteLengthCredentialWithExcessTerms() {
    byte[] cbor =
        new CborWriter()
            .beginIndefiniteArray()
            .writeUInt(0)
            .writeBytes(filled(28, 0x77))
            .writeUInt(7) // excess term before the break
            .writeBreak()
            .toByteArray();
    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> ConwayCbor.readCredential(reader(cbor)));
    assertTrue(e.getMessage().contains("excess terms"), e.getMessage());
  }

  // ---- ConwayTx (the consensus deposit/witness certificate pass) --------------------------------

  /** A tx body {0: [], 2: fee, 4: [ [certTag, <credential>] ]} with a raw credential encoding. */
  private static byte[] certBody(int certTag, byte[] credential) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0) // inputs
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(170_000) // fee
        .writeUInt(4) // certificates
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(certTag)
        .writeEncoded(credential)
        .toByteArray();
  }

  private static byte[] credential(long type, byte[] hash) {
    return new CborWriter().writeArrayHeader(2).writeUInt(type).writeBytes(hash).toByteArray();
  }

  @Test
  void conwayTxAcceptsKeyAndScriptStakeDeregistrations() {
    byte[] hash = filled(28, 0x81);
    Transaction key = ConwayTx.decodeBody(certBody(1, credential(0, hash)));
    assertEquals(1, key.requiredKeyWitnesses().size(), "a key credential must be vkey-witnessed");
    assertEquals(0, key.requiredScriptWitnesses().size());

    Transaction script = ConwayTx.decodeBody(certBody(1, credential(1, hash)));
    assertEquals(0, script.requiredKeyWitnesses().size());
    assertEquals(
        1, script.requiredScriptWitnesses().size(), "a script credential is a script need");
  }

  @Test
  void conwayTxRejectsStakeDeregistrationWithTypeTagTwo() {
    // The mainnet-reachable case: bean admitted this as a key credential and re-diffused the tx.
    byte[] body = certBody(1, credential(2, filled(28, 0x82)));
    assertThrows(IllegalStateException.class, () -> ConwayTx.decodeBody(body));
  }

  @Test
  void conwayTxRejectsThreeElementStakeRegistrationCredential() {
    byte[] threeElement =
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(0)
            .writeBytes(filled(28, 0x83))
            .writeUInt(9)
            .toByteArray();
    byte[] body = certBody(0, threeElement);
    assertThrows(IllegalStateException.class, () -> ConwayTx.decodeBody(body));
  }

  // ---- StakeDelegationCerts / DelegationCerts (the σ and DRep folds) ----------------------------

  /** certificates = [ [certTag, <credential>, ...rest] ]. */
  private static byte[] certificates(int certTag, byte[] credential, byte[]... rest) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2 + rest.length)
            .writeUInt(certTag)
            .writeEncoded(credential);
    for (byte[] item : rest) {
      w.writeEncoded(item);
    }
    return w.toByteArray();
  }

  private static byte[] poolKeyHash(int b) {
    return new CborWriter().writeBytes(filled(28, b)).toByteArray();
  }

  @Test
  void stakeDelegationCertsAcceptsAKeyCredentialDelegation() {
    byte[] staker = filled(28, 0x91);
    StakeDelegationCerts.TxStakeCerts certs =
        StakeDelegationCerts.decodeCertificates(
            reader(certificates(2, credential(0, staker), poolKeyHash(0x92))));
    assertEquals(1, certs.poolDelegations().size());
    assertEquals(Credential.keyHash(staker), certs.poolDelegations().get(0).staker());
  }

  @Test
  void stakeDelegationCertsRejectsTypeTagTwo() {
    byte[] cbor = certificates(2, credential(2, filled(28, 0x93)), poolKeyHash(0x94));
    assertThrows(
        IllegalStateException.class, () -> StakeDelegationCerts.decodeCertificates(reader(cbor)));
  }

  @Test
  void delegationCertsAcceptsAKeyCredentialVoteDelegation() {
    byte[] staker = filled(28, 0xA1);
    byte[] drep =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(filled(28, 0xA2))
            .toByteArray();
    DelegationCerts.TxDelegations d =
        DelegationCerts.decodeCertificates(reader(certificates(9, credential(0, staker), drep)));
    assertEquals(1, d.voteDelegations().size());
    assertEquals(Credential.keyHash(staker), d.voteDelegations().get(0).staker());
  }

  @Test
  void delegationCertsRejectsTypeTagTwo() {
    byte[] drep =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(filled(28, 0xA3))
            .toByteArray();
    byte[] cbor = certificates(9, credential(2, filled(28, 0xA4)), drep);
    assertThrows(
        IllegalStateException.class, () -> DelegationCerts.decodeCertificates(reader(cbor)));
  }

  // ---- Governance (committee cold credentials) --------------------------------------------------

  /** proposal_procedures = [ [deposit, reward_account, [4, nil, removed, {}, 1/2], anchor] ]. */
  private static byte[] updateCommittee(byte[] removedCredential) {
    return new CborWriter()
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(1_000_000L)
        .writeBytes(filled(29, 0xE0))
        .writeArrayHeader(5)
        .writeUInt(4)
        .writeNull() // prev gov_action_id
        .writeArrayHeader(1)
        .writeEncoded(removedCredential) // set<committee_cold_credential>
        .writeMapHeader(0) // added
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(2) // quorum unit_interval
        .writeNull() // anchor
        .toByteArray();
  }

  @Test
  void governanceAcceptsAKeyCommitteeColdCredential() {
    byte[] cold = filled(28, 0xB1);
    List<Governance.ProposalProcedure> ps =
        Governance.decodeProposalProcedures(reader(updateCommittee(credential(0, cold))));
    Governance.GovAction.UpdateCommittee action =
        (Governance.GovAction.UpdateCommittee) ps.get(0).action();
    assertEquals(List.of(Credential.keyHash(cold)), action.removed());
  }

  @Test
  void governanceRejectsCommitteeColdCredentialWithTypeTagTwo() {
    byte[] cbor = updateCommittee(credential(2, filled(28, 0xB2)));
    assertThrows(
        IllegalStateException.class, () -> Governance.decodeProposalProcedures(reader(cbor)));
  }
}
