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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.NativeScript;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * Regression C-CRIT-01: several CBOR <em>discriminant</em> reads narrowed the raw 64-bit {@code
 * readUInt()} result with a bare {@code (int)} cast and then switched on the int. The cast keeps
 * only the low 32 bits, so a hostile uint such as {@code 0x1_0000_0001} aliased the valid tag
 * {@code 1} and was dispatched to that case — while cardano-ledger decodes every one of these tags
 * as a <em>bounded</em> word and fails the whole decode on any value outside the closed set:
 *
 * <ul>
 *   <li><b>certificate tag</b> (closed set 0..18) — Conway {@code TxCert} is decoded with {@code
 *       decodeRecordSum}, whose out-of-set verdict is {@code invalidKey};
 *   <li><b>drep</b> (closed set 0..3) — same {@code decodeRecordSum}/{@code invalidKey} shape;
 *   <li><b>native_script tag</b> (closed set 0..5) — Allegra {@code Timelock}, same shape;
 *   <li><b>redeemer_tag</b> (closed set 0..5) — Alonzo {@code instance DecCBOR Tag} via {@code
 *       word8ToTag}, a {@code Word8} enum ({@code DecoderErrorCustom "Tag" "Unknown redeemer
 *       tag"}).
 * </ul>
 *
 * <p>Accept-invalid: a transaction carrying such an aliased discriminant is rejected by every
 * upstream node at deserialization but was decoded (and could be admitted/diffused) by bean. The
 * fix routes each read through {@code StrictCborReader.readSmallTag(max)}, which validates the full
 * 64-bit argument against {@code [0, max]} <em>before</em> narrowing and throws {@link
 * CborException} — the reject these decode paths already propagate (a wrong major type at the same
 * position throws it today).
 *
 * <p><b>Red observable</b> (fix stashed): each {@code *AliasIsRejected} test fails because the
 * aliased discriminant decodes successfully as its low-32-bit tag. The valid-tag and small
 * out-of-range controls pass in both worlds (no over-reject, no under-reject).
 */
final class Regression_crit01_discriminant_uint64_alias {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A minimal Conway body {0: [one input], 1: [], 2: fee, 4: certificates} with caller certs. */
  private static byte[] bodyWithCerts(Consumer<CborWriter> certs) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x01))
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2) // fee
            .writeUInt(170_000)
            .writeUInt(4); // certificates
    certs.accept(w);
    return w.toByteArray();
  }

  /** One {@code [certTag, stake_credential]} certificate (the tag 0/1 shape). */
  private static byte[] bodyWithTwoFieldCert(long certTag) {
    return bodyWithCerts(
        w ->
            w.writeArrayHeader(1)
                .writeArrayHeader(2) // [tag, stake_credential]
                .writeUInt(certTag)
                .writeArrayHeader(2) // credential = [0, addr_keyhash]
                .writeUInt(0)
                .writeBytes(filled(28, 0x02)));
  }

  /** One {@code vote_deleg = [9, stake_credential, drep]} certificate with a payload-free drep. */
  private static byte[] bodyWithVoteDelegCert(long drepTag) {
    return bodyWithCerts(
        w ->
            w.writeArrayHeader(1)
                .writeArrayHeader(3) // [9, stake_credential, drep]
                .writeUInt(9)
                .writeArrayHeader(2)
                .writeUInt(0)
                .writeBytes(filled(28, 0x02))
                .writeArrayHeader(1) // drep = [2] (always_abstain) — or its alias
                .writeUInt(drepTag));
  }

  /** A native script leaf {@code [tag, 5]} (the invalid_before shape). */
  private static byte[] invalidBeforeScript(long scriptTag) {
    return new CborWriter().writeArrayHeader(2).writeUInt(scriptTag).writeUInt(5).toByteArray();
  }

  /** A witness_set {5: { [tag, 0] => [42, [0, 0]] }} — the Conway map redeemer form. */
  private static byte[] mapFormRedeemerWitnessSet(long tag) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(5)
        .writeMapHeader(1)
        .writeArrayHeader(2) // key: [tag, index]
        .writeUInt(tag)
        .writeUInt(0)
        .writeArrayHeader(2) // value: [data, ex_units]
        .writeUInt(42)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(0)
        .toByteArray();
  }

  /** A witness_set {5: [ [tag, 0, 42, [0, 0]] ]} — the legacy Alonzo array redeemer form. */
  private static byte[] legacyFormRedeemerWitnessSet(long tag) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(5)
        .writeArrayHeader(1)
        .writeArrayHeader(4) // [tag, index, data, ex_units]
        .writeUInt(tag)
        .writeUInt(0)
        .writeUInt(42)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(0)
        .toByteArray();
  }

  /** True when {@code haystack} contains the 9-byte major-0 uint64 encoding of {@code v}. */
  private static boolean containsUint64Header(byte[] haystack, long v) {
    byte[] needle = new byte[9];
    needle[0] = (byte) 0x1B;
    for (int i = 0; i < 8; i++) {
      needle[8 - i] = (byte) (v >>> (i * 8));
    }
    outer:
    for (int i = 0; i + needle.length <= haystack.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return true;
    }
    return false;
  }

  @Test
  void theFixturesEmitFullWidthUint64Discriminants() {
    // Sanity: the aliased discriminant really is on the wire as a 9-byte major-0 uint (1b …), so
    // a node-side bounded-word decoder sees the full 64-bit value, not a shortened alias.
    assertTrue(containsUint64Header(bodyWithTwoFieldCert(0x1_0000_0001L), 0x1_0000_0001L));
    assertTrue(containsUint64Header(mapFormRedeemerWitnessSet(0x1_0000_0000L), 0x1_0000_0000L));
  }

  // ---- certificate tag (closed set 0..18) ---------------------------------

  @Test
  void certificateTagAliasIsRejected() {
    // 0x1_0000_0001 narrows to 1 — bean used to dispatch it as stake_deregistration.
    CborException e =
        assertThrows(
            CborException.class,
            () -> ConwayTx.decodeBody(bodyWithTwoFieldCert(0x1_0000_0001L)));
    assertTrue(e.getMessage().contains("4294967297"), e.getMessage());
    // 0x1_0000_0000 narrows to 0 — likewise dispatched as stake_registration.
    assertThrows(
        CborException.class, () -> ConwayTx.decodeBody(bodyWithTwoFieldCert(0x1_0000_0000L)));
    // And a 2^63-range value whose low bits alias 1 is the same class.
    assertThrows(
        CborException.class,
        () -> ConwayTx.decodeBody(bodyWithTwoFieldCert(0x8000_0000_0000_0001L)));
  }

  @Test
  void validCertificateTagsStillDecode() {
    // Over-reject control: the genuine tags the aliases point at are unchanged.
    Transaction dereg = ConwayTx.decodeBody(bodyWithTwoFieldCert(1));
    assertEquals(1, dereg.certificates().keyDeregistrations());
    assertInstanceOf(Cert.UnRegStaking.class, dereg.certificates().certs().get(0));
    Transaction reg = ConwayTx.decodeBody(bodyWithTwoFieldCert(0));
    assertEquals(1, reg.certificates().keyRegistrations());
  }

  @Test
  void aSmallOutOfRangeCertificateTagIsStillRejected() {
    // Under-reject control (regime-agnostic): the first tag past the closed set stays rejected.
    // That set grew by exactly one when cardano-ledger#6048 added the Dijkstra
    // bls_key_registration_cert at tag 19 (see Regression_leios_bls_key_registration_cert_tag19),
    // so the control moved from 19 to 20 — the alias guard itself is unchanged.
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeBody(bodyWithTwoFieldCert(20)));
  }

  // ---- drep (closed set 0..3) ---------------------------------------------

  @Test
  void drepTagAliasIsRejected() {
    // 0x1_0000_0002 narrows to 2 — bean used to read it as always_abstain.
    CborException e =
        assertThrows(
            CborException.class,
            () -> ConwayTx.decodeBody(bodyWithVoteDelegCert(0x1_0000_0002L)));
    assertTrue(e.getMessage().contains("4294967298"), e.getMessage());
  }

  @Test
  void aValidDrepStillDecodes() {
    Transaction tx = ConwayTx.decodeBody(bodyWithVoteDelegCert(2));
    Cert.DelegStaking deleg =
        assertInstanceOf(Cert.DelegStaking.class, tx.certificates().certs().get(0));
    Cert.Delegatee.Vote vote = assertInstanceOf(Cert.Delegatee.Vote.class, deleg.delegatee());
    assertInstanceOf(Cert.DRep.AlwaysAbstain.class, vote.drep());
  }

  @Test
  void aSmallOutOfRangeDrepIsStillRejected() {
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeBody(bodyWithVoteDelegCert(4)));
  }

  // ---- native_script tag (closed set 0..5) --------------------------------

  @Test
  void nativeScriptTagAliasIsRejected() {
    // 0x1_0000_0004 narrows to 4 — bean used to read it as invalid_before.
    CborException e =
        assertThrows(
            CborException.class, () -> NativeScript.decode(invalidBeforeScript(0x1_0000_0004L)));
    assertTrue(e.getMessage().contains("4294967300"), e.getMessage());
  }

  @Test
  void validNativeScriptTagsStillDecode() {
    assertInstanceOf(NativeScript.InvalidBefore.class, NativeScript.decode(invalidBeforeScript(4)));
    // A container control: script_all over one leaf still decodes.
    byte[] all =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(4)
            .writeUInt(5)
            .toByteArray();
    assertInstanceOf(NativeScript.All.class, NativeScript.decode(all));
  }

  @Test
  void aSmallOutOfRangeNativeScriptTagIsStillRejected() {
    assertThrows(RuntimeException.class, () -> NativeScript.decode(invalidBeforeScript(6)));
  }

  // ---- redeemer_tag (closed set 0..5), both wire forms --------------------

  @Test
  void mapFormRedeemerTagAliasIsRejected() {
    // 0x1_0000_0000 narrows to 0 — bean used to admit it as Spend (the harness's 2^32 vector).
    CborException e =
        assertThrows(
            CborException.class,
            () -> ConwayTx.decodeWitnessSet(mapFormRedeemerWitnessSet(0x1_0000_0000L)));
    assertTrue(e.getMessage().contains("4294967296"), e.getMessage());
  }

  @Test
  void legacyFormRedeemerTagAliasIsRejected() {
    // 0x1_0000_0001 narrows to 1 — bean used to admit it as Mint via the Alonzo list form.
    CborException e =
        assertThrows(
            CborException.class,
            () -> ConwayTx.decodeWitnessSet(legacyFormRedeemerWitnessSet(0x1_0000_0001L)));
    assertTrue(e.getMessage().contains("4294967297"), e.getMessage());
  }

  @Test
  void validRedeemerTagsStillDecodeInBothForms() {
    WitnessSet map = ConwayTx.decodeWitnessSet(mapFormRedeemerWitnessSet(0));
    assertEquals(1, map.redeemers().size());
    assertEquals(WitnessSet.Redeemer.Tag.SPEND, map.redeemers().get(0).tag());
    WitnessSet legacy = ConwayTx.decodeWitnessSet(legacyFormRedeemerWitnessSet(1));
    assertEquals(1, legacy.redeemers().size());
    assertEquals(WitnessSet.Redeemer.Tag.MINT, legacy.redeemers().get(0).tag());
  }

  @Test
  void aSmallOutOfRangeRedeemerTagIsStillRejected() {
    assertThrows(
        RuntimeException.class, () -> ConwayTx.decodeWitnessSet(mapFormRedeemerWitnessSet(6)));
    assertThrows(
        RuntimeException.class, () -> ConwayTx.decodeWitnessSet(legacyFormRedeemerWitnessSet(6)));
  }
}
