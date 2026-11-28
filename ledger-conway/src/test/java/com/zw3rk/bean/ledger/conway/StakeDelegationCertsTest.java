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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Plan 1b ({@code lode/plan/block-producer-readiness.md}): decoding a tx body's stake-side
 * certificates — the {@code stake_credential → pool_keyhash} bindings, (de)registrations, and pool
 * registration/retirement that maintain a live stake distribution for leader election. Vectors are
 * built to the upstream Conway CDDL ({@code eras/conway/impl/cddl/data/conway.cddl}); {@code
 * credential = [0, addr_keyhash // 1, script_hash]}, and {@code pool_keyhash}/{@code vrf_keyhash}
 * are bare byte strings.
 */
final class StakeDelegationCertsTest {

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

  // ---- positive cases --------------------------------------------------------------------------

  @Test
  void decodesStakeDelegation() {
    // certificates = [ (2, [0, staker], poolId) ]
    byte[] staker = filled(28, 0x11);
    byte[] poolId = filled(28, 0xAA);
    CborWriter w = new CborWriter().writeArrayHeader(1).writeArrayHeader(3).writeUInt(2);
    cred(w, 0, staker);
    w.writeBytes(poolId);

    TxStakeCerts c = StakeDelegationCerts.decodeCertificates(reader(w.toByteArray()));
    assertEquals(1, c.poolDelegations().size());
    PoolDelegation pd = c.poolDelegations().get(0);
    assertEquals(Credential.keyHash(staker), pd.staker());
    assertArrayEquals(poolId, pd.poolId());
    assertTrue(c.stakeRegistrations().isEmpty());
  }

  @Test
  void decodesStakeVoteDelegationSkippingDRep() {
    // certificates = [ (10, [0, staker], poolId, [0, drep]) ] — pool extracted, drep skipped
    byte[] staker = filled(28, 0x11);
    byte[] poolId = filled(28, 0xAA);
    CborWriter w = new CborWriter().writeArrayHeader(1).writeArrayHeader(4).writeUInt(10);
    cred(w, 0, staker);
    w.writeBytes(poolId);
    cred(w, 0, filled(28, 0x22)); // drep credential

    TxStakeCerts c = StakeDelegationCerts.decodeCertificates(reader(w.toByteArray()));
    assertEquals(1, c.poolDelegations().size());
    assertArrayEquals(poolId, c.poolDelegations().get(0).poolId());
    assertTrue(c.stakeRegistrations().isEmpty());
  }

  @Test
  void decodesRegisterAndDelegate() {
    // certificates = [ (11, [0, staker], poolId, coin) ] — both registers and delegates
    byte[] staker = filled(28, 0x11);
    byte[] poolId = filled(28, 0xAA);
    CborWriter w = new CborWriter().writeArrayHeader(1).writeArrayHeader(4).writeUInt(11);
    cred(w, 0, staker);
    w.writeBytes(poolId).writeUInt(2_000_000L); // deposit coin

    TxStakeCerts c = StakeDelegationCerts.decodeCertificates(reader(w.toByteArray()));
    assertEquals(1, c.poolDelegations().size());
    assertArrayEquals(poolId, c.poolDelegations().get(0).poolId());
    assertEquals(1, c.stakeRegistrations().size());
    assertEquals(Credential.keyHash(staker), c.stakeRegistrations().get(0));
  }

  @Test
  void decodesRegistrationAndDeregistrationWithKeyAndScriptCreds() {
    // certificates = [ (7, [0, a], coin), (8, [1, b], coin) ]
    byte[] keyCred = filled(28, 0x11);
    byte[] scriptCred = filled(28, 0x33);
    CborWriter w = new CborWriter().writeArrayHeader(2);
    w.writeArrayHeader(3).writeUInt(7);
    cred(w, 0, keyCred);
    w.writeUInt(2_000_000L);
    w.writeArrayHeader(3).writeUInt(8);
    cred(w, 1, scriptCred);
    w.writeUInt(2_000_000L);

    TxStakeCerts c = StakeDelegationCerts.decodeCertificates(reader(w.toByteArray()));
    assertEquals(1, c.stakeRegistrations().size());
    assertEquals(Credential.keyHash(keyCred), c.stakeRegistrations().get(0));
    assertEquals(1, c.stakeDeregistrations().size());
    assertEquals(Credential.scriptHash(scriptCred), c.stakeDeregistrations().get(0));
    assertTrue(c.poolDelegations().isEmpty());
  }

  @Test
  void decodesPoolRegistrationAndRetirement() {
    // pool_registration = (3, operator, vrf, pledge, cost, margin, reward_account, owners, relays,
    // metadata) — a 10-element array. The reward account is a 29-byte stake address (header 0xE1 =
    // key, testnet), the owner a bare 28-byte addr_keyhash, margin a tag-30 unit_interval.
    byte[] poolId = filled(28, 0xAA);
    byte[] vrf = filled(32, 0xBB);
    byte[] rewardAcct = new byte[29];
    rewardAcct[0] = (byte) 0xE1;
    Arrays.fill(rewardAcct, 1, 29, (byte) 0x44);
    byte[] owner = filled(28, 0x88);
    CborWriter w = new CborWriter().writeArrayHeader(2);
    w.writeArrayHeader(10).writeUInt(3);
    w.writeBytes(poolId).writeBytes(vrf); // operator, vrf_keyhash
    w.writeUInt(1_000_000L).writeUInt(340L); // pledge, cost
    w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(50); // margin = 1/50 (unit_interval)
    w.writeBytes(rewardAcct); // reward_account
    w.writeArrayHeader(1).writeBytes(owner); // pool_owners
    w.writeArrayHeader(0); // relays
    w.writeNull(); // pool_metadata
    // pool_retirement = (4, pool_keyhash, epoch_no)
    w.writeArrayHeader(3).writeUInt(4).writeBytes(poolId).writeUInt(500L);

    TxStakeCerts c = StakeDelegationCerts.decodeCertificates(reader(w.toByteArray()));
    assertEquals(1, c.poolRegistrations().size());
    StakeDelegationCerts.PoolRegistration reg = c.poolRegistrations().get(0);
    assertArrayEquals(poolId, reg.poolId());
    assertArrayEquals(vrf, reg.vrfKeyHash());
    assertEquals(1_000_000L, reg.params().pledge());
    assertEquals(340L, reg.params().cost());
    assertEquals(Ratio.of(1, 50), reg.params().margin());
    assertEquals(Credential.keyHash(filled(28, 0x44)), reg.params().rewardAccount());
    assertEquals(List.of(Credential.keyHash(owner)), reg.params().owners());
    assertEquals(1, c.poolRetirements().size());
    assertArrayEquals(poolId, c.poolRetirements().get(0).poolId());
    assertEquals(500L, c.poolRetirements().get(0).epoch());
  }

  @Test
  void fromTxBodyReadsOnlyCertificateKey() {
    // transaction_body = { 0: [inputs-stub], 4: certificates, 3: fee-stub } — only key 4 is read.
    byte[] staker = filled(28, 0x11);
    byte[] poolId = filled(28, 0xAA);
    CborWriter w = new CborWriter().writeMapHeader(3);
    w.writeUInt(0).writeArrayHeader(0); // inputs (skipped)
    w.writeUInt(4).writeArrayHeader(1).writeArrayHeader(3).writeUInt(2);
    cred(w, 0, staker);
    w.writeBytes(poolId);
    w.writeUInt(3).writeUInt(170_000L); // fee (skipped)

    TxStakeCerts c = StakeDelegationCerts.fromTxBody(w.toByteArray());
    assertEquals(1, c.poolDelegations().size());
    assertArrayEquals(poolId, c.poolDelegations().get(0).poolId());
  }

  // ---- negative / robustness cases -------------------------------------------------------------

  @Test
  void emptyWhenNoCertificateKey() {
    // transaction_body = { 0: [], 3: fee } — no key 4
    CborWriter w = new CborWriter().writeMapHeader(2);
    w.writeUInt(0).writeArrayHeader(0);
    w.writeUInt(3).writeUInt(170_000L);
    assertTrue(StakeDelegationCerts.fromTxBody(w.toByteArray()).isEmpty());
  }

  @Test
  void emptyForVoteOnlyAndDRepCerts() {
    // certificates = [ (9, [0, staker], [0, drep]), (16, [0, drep], coin, null) ] — neither binds a
    // pool nor (de)registers stake, and the reader must stay aligned across both.
    CborWriter w = new CborWriter().writeArrayHeader(2);
    w.writeArrayHeader(3).writeUInt(9);
    cred(w, 0, filled(28, 0x11));
    cred(w, 0, filled(28, 0x22));
    w.writeArrayHeader(4).writeUInt(16);
    cred(w, 0, filled(28, 0x33));
    w.writeUInt(500_000L).writeNull();

    assertTrue(StakeDelegationCerts.decodeCertificates(reader(w.toByteArray())).isEmpty());
  }

  @Test
  void drepAnchorIsCanonicalAcrossDefiniteAndHeaderFirstFramings() {
    // fromTxBody decodes the TxPartGrammar-normalised body: a header-first anchor (9fff url hash
    // on the wire) reaches the decoder as definite 9802, while its definite twin stays 82. The
    // retained anchor must be byte-identical — the canonical 82 form cardano-ledger's Rec-based
    // EncCBOR Anchor (BaseTypes.hs) emits — in both cases. On the old verbatim-retention code the
    // header-first side retained 9802 and this failed.
    byte[] hash = filled(32, 0x22);
    byte[] canonical =
        new CborWriter().writeArrayHeader(2).writeText("https:").writeBytes(hash).toByteArray();
    assertEquals(
        (byte) 0x82, canonical[0], "the canonical anchor is the short definite array form");
    byte[] urlPart = new CborWriter().writeText("https:").toByteArray();
    byte[] hashPart = new CborWriter().writeBytes(hash).toByteArray();

    assertArrayEquals(
        canonical,
        retainedAnchor(bodyWithAnchor(canonical)),
        "the definite anchor is retained canonically");
    byte[] headerFirst = new byte[2 + urlPart.length + hashPart.length];
    headerFirst[0] = (byte) 0x9F;
    headerFirst[1] = (byte) 0xFF;
    System.arraycopy(urlPart, 0, headerFirst, 2, urlPart.length);
    System.arraycopy(hashPart, 0, headerFirst, 2 + urlPart.length, hashPart.length);
    assertArrayEquals(
        canonical,
        retainedAnchor(bodyWithAnchor(headerFirst)),
        "the header-first anchor canonicalises to the same bytes");
  }

  /** A minimal tx body {@code {4: [(16, [0, drep], deposit, anchor)]}} with the raw anchor bytes. */
  private static byte[] bodyWithAnchor(byte[] anchorItem) {
    CborWriter w = new CborWriter().writeMapHeader(1);
    w.writeUInt(4).writeArrayHeader(1);
    w.writeArrayHeader(4).writeUInt(16);
    cred(w, 0, filled(28, 0x33));
    w.writeUInt(2_000_000L);
    w.writeEncoded(anchorItem);
    return w.toByteArray();
  }

  /** The retained anchor of the single tag-16 cert in {@code body}. */
  private static byte[] retainedAnchor(byte[] body) {
    TxStakeCerts c = StakeDelegationCerts.fromTxBody(body);
    assertEquals(2, c.drepCerts().size(), "registration + anchor update");
    assertTrue(
        c.drepCerts().get(1) instanceof StakeDelegationCerts.DRepAnchorUpdate,
        "tag 16 carries an anchor update");
    return ((StakeDelegationCerts.DRepAnchorUpdate) c.drepCerts().get(1))
        .anchorCbor()
        .orElseThrow(() -> new AssertionError("the anchor is present"));
  }

  @Test
  void poolIdAccessorReturnsDefensiveCopy() {
    byte[] poolId = filled(28, 0xAA);
    PoolDelegation pd = new PoolDelegation(Credential.keyHash(filled(28, 0x11)), poolId);
    pd.poolId()[0] = 0x00; // mutating the returned array must not affect the record
    assertArrayEquals(filled(28, 0xAA), pd.poolId());
  }

  @Test
  void capturesExplicitRegistrationDepositsPerConwayCertTag() {
    // The N2C GetStakeDelegDeposits reply serves the ACTUAL deposit each cred paid — so the decoder
    // must capture the explicit coin from every Conway reg cert: reg_cert (7) field 2,
    // stake_reg_deleg_cert (11) field 3, vote_reg_deleg_cert (12) field 3, stake_vote_reg_deleg_cert
    // (13) field 4. The deprecated stake_registration (0) carries none → omitted.
    byte[] c7 = filled(28, 0x07);
    byte[] c11 = filled(28, 0x11);
    byte[] c12 = filled(28, 0x12);
    byte[] c13 = filled(28, 0x13);
    byte[] c0 = filled(28, 0x00);
    byte[] pool = filled(28, 0xAA);

    CborWriter w = new CborWriter().writeArrayHeader(5);
    // (7, [0, c7], 100)
    w.writeArrayHeader(3).writeUInt(7);
    cred(w, 0, c7);
    w.writeUInt(100L);
    // (11, [0, c11], pool, 110)
    w.writeArrayHeader(4).writeUInt(11);
    cred(w, 0, c11);
    w.writeBytes(pool).writeUInt(110L);
    // (12, [0, c12], [2] drep-abstain, 120)
    w.writeArrayHeader(4).writeUInt(12);
    cred(w, 0, c12);
    w.writeArrayHeader(1).writeUInt(2); // drep = always-abstain
    w.writeUInt(120L);
    // (13, [0, c13], pool, [3] drep-no-confidence, 130)
    w.writeArrayHeader(5).writeUInt(13);
    cred(w, 0, c13);
    w.writeBytes(pool);
    w.writeArrayHeader(1).writeUInt(3); // drep = always-no-confidence
    w.writeUInt(130L);
    // (0, [0, c0]) — deprecated, no deposit
    w.writeArrayHeader(2).writeUInt(0);
    cred(w, 0, c0);

    TxStakeCerts c = StakeDelegationCerts.decodeCertificates(reader(w.toByteArray()));
    assertEquals(100L, c.registrationDeposits().get(Credential.keyHash(c7)), "reg_cert (7)");
    assertEquals(110L, c.registrationDeposits().get(Credential.keyHash(c11)), "reg_deleg (11)");
    assertEquals(120L, c.registrationDeposits().get(Credential.keyHash(c12)), "vote_reg_deleg (12)");
    assertEquals(130L, c.registrationDeposits().get(Credential.keyHash(c13)), "stake_vote (13)");
    assertNull(
        c.registrationDeposits().get(Credential.keyHash(c0)), "deprecated tag-0 carries no deposit");
    // All five credentials are still registered (the deposit capture must not break registration).
    assertEquals(5, c.stakeRegistrations().size());
  }

  @Test
  void poolRegistrationCapturesVerbatimRelaysAndMetadataSubCbor() {
    // The N2C GetStakePoolParams/GetPoolState replies must re-emit the relays + metadata fields
    // byte-identically to what the pool registered with. So decoding a pool_registration cert must
    // capture the *verbatim* relays-array and metadata-field CBOR (not just the normalised model).
    // Vector: a single_host_addr (ipv4 + a port) relay and a [url, hash] metadata.
    byte[] poolId = filled(28, 0xAA);
    byte[] vrf = filled(32, 0xBB);
    byte[] rewardAcct = new byte[29];
    rewardAcct[0] = (byte) 0xE1;
    Arrays.fill(rewardAcct, 1, 29, (byte) 0x44);
    byte[] owner = filled(28, 0x88);
    byte[] ipv4 = {1, 2, 3, 4};
    byte[] metaHash = filled(32, 0x77);

    // Build the relays sub-CBOR independently so we can assert the captured bytes equal it exactly.
    byte[] relaysCbor =
        new CborWriter()
            .writeArrayHeader(1) // [* relay]
            .writeArrayHeader(4) // single_host_addr = [0, port, ipv4, nil]
            .writeUInt(0)
            .writeUInt(3001)
            .writeBytes(ipv4)
            .writeNull()
            .toByteArray();
    byte[] metadataCbor =
        new CborWriter()
            .writeArrayHeader(2) // pool_metadata = [url, hash]
            .writeText("https://x")
            .writeBytes(metaHash)
            .toByteArray();

    CborWriter w = new CborWriter().writeArrayHeader(1);
    w.writeArrayHeader(10).writeUInt(3);
    w.writeBytes(poolId).writeBytes(vrf);
    w.writeUInt(1_000_000L).writeUInt(340L);
    w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(50);
    w.writeBytes(rewardAcct);
    w.writeArrayHeader(1).writeBytes(owner);
    w.writeEncoded(relaysCbor); // relays (verbatim)
    w.writeEncoded(metadataCbor); // pool_metadata (verbatim)

    TxStakeCerts c = StakeDelegationCerts.decodeCertificates(reader(w.toByteArray()));
    assertEquals(1, c.poolRegistrations().size());
    PoolParameters pp = c.poolRegistrations().get(0).params();
    assertTrue(pp.rawRelays().isPresent(), "relays sub-CBOR captured verbatim");
    assertArrayEquals(relaysCbor, pp.rawRelays().get(), "relays bytes are byte-identical");
    assertTrue(pp.rawMetadata().isPresent(), "metadata sub-CBOR captured verbatim");
    assertArrayEquals(metadataCbor, pp.rawMetadata().get(), "metadata bytes are byte-identical");
  }

  @Test
  void poolRegistrationWithNullMetadataCapturesTheNull() {
    // A pool registered with no metadata: pool_metadata = null (f6). The captured raw metadata must
    // be exactly the CBOR null, so the reply re-emits f6 (== encodeNullStrictMaybe SNothing).
    byte[] poolId = filled(28, 0xAA);
    byte[] vrf = filled(32, 0xBB);
    byte[] rewardAcct = new byte[29];
    rewardAcct[0] = (byte) 0xE1;
    Arrays.fill(rewardAcct, 1, 29, (byte) 0x44);

    CborWriter w = new CborWriter().writeArrayHeader(1);
    w.writeArrayHeader(10).writeUInt(3);
    w.writeBytes(poolId).writeBytes(vrf);
    w.writeUInt(0L).writeUInt(0L);
    w.writeTag(30).writeArrayHeader(2).writeUInt(0).writeUInt(1);
    w.writeBytes(rewardAcct);
    w.writeArrayHeader(0); // no owners
    w.writeArrayHeader(0); // no relays
    w.writeNull(); // pool_metadata = null

    TxStakeCerts c = StakeDelegationCerts.decodeCertificates(reader(w.toByteArray()));
    PoolParameters pp = c.poolRegistrations().get(0).params();
    assertTrue(pp.rawMetadata().isPresent(), "the null metadata field is still captured");
    assertArrayEquals(new byte[] {(byte) 0xf6}, pp.rawMetadata().get(), "CBOR null captured");
  }

  @Test
  void decodesPoolRegistrationWithASingleHostNameRelay_realCardanoCliCert() {
    // A `cardano-cli conway stake-pool registration-certificate` output (one relay on port 3001,
    // margin 1/1, metadata), wrapped in a 1-element certificates array. Conway-encoded: owners is a
    // tag-258 set (d90102), relays a [* relay] array carrying one single_host_name
    // [1, 3001, <the host asserted below>]. The other pool-reg test uses an EMPTY relay
    // list, so the non-empty relay decode (which feeds LedgerState.poolRelays for peer discovery)
    // was never exercised — this is the regression for bean's poolRelays-from-followed-cert gap.
    //
    // BEAN-AR-20260818-37: the two text fields were re-encoded onto RFC-2606 documentation values.
    // The captured original carried the owner's live pool DNS *and*, unremarked by that finding, an
    // owner GitHub metadata URL — both are text strings inside the signed-over bytes, so redacting
    // them means re-encoding their length prefixes, not editing characters in place. Every other
    // byte is the verbatim cli output: this test decodes structure, and the host/URL values are
    // incidental to it, so neutral values exercise exactly the same decode path.
    byte[] cert =
        HexFormat.of()
            .parseHex(
                "8a03581c83232a31a7f369620d6102f0b4aab06a7d057f655f0e60d843cca00b58206265a221"
                    + "9d098abd483ea83f8bfb9fe0050555e42e75c2c34922803a24f43f96001a3ccbf700d81e8201"
                    + "01581de0ea49f1d461a2dc77fbfcc0c1c1881aeaeebdefbe0c390748b1e0ea8cd9010281581c"
                    + "ea49f1d461a2dc77fbfcc0c1c1881aeaeebdefbe0c390748b1e0ea8c818301190bb97172656c"
                    + "61792e6578616d706c652e636f6d82782668747470733a2f2f6578616d706c652e636f6d2f70"
                    + "6f6f6c2d6d657461646174612e6a736f6e582046c5140eb2a74abde8d689a19825d9d6720f6b"
                    + "920943bad43869320425210df2");
    byte[] certs = new byte[cert.length + 1];
    certs[0] = (byte) 0x81; // certificates = [ cert ]
    System.arraycopy(cert, 0, certs, 1, cert.length);

    TxStakeCerts c = StakeDelegationCerts.decodeCertificates(reader(certs));

    assertEquals(1, c.poolRegistrations().size());
    StakeDelegationCerts.PoolRegistration reg = c.poolRegistrations().get(0);
    assertEquals(Ratio.of(1, 1), reg.params().margin(), "margin 1/1 = 100%");
    assertEquals(
        List.of(new Relay.Host("relay.example.com", 3001)),
        reg.params().relays(),
        "the single_host_name relay must survive the decode (feeds poolRelays)");
  }
}
