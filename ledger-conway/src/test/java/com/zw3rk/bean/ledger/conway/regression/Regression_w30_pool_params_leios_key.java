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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Regression — the Leios {@code prototype-2026w30} {@code pool_params} break that wedged a live
 * magic-164 producer.
 *
 * <p><b>What happened.</b> cardano-ledger {@code fb8d6f8a8} (shipped in {@code
 * cardano-node@leios-prototype 7002fd091}, 2026-07-24) added an <em>optional</em> {@code leios_key}
 * to {@code pool_params} at <b>position 3</b>, gated on protocol version ≥ 12 — i.e. Dijkstra, i.e.
 * magic-164:
 *
 * <pre>
 *   pool_params = (   operator       : pool_keyhash
 *                 ,   vrf_keyhash    : vrf_keyhash
 *                 , ? leios_key      : leios_key/ nil     ; NEW
 *                 ,   pledge         : coin
 *                 ,   … )
 *   leios_key = [leios_pubkey : bytes .size 96, leios_possessionproof : bytes .size 48]
 * </pre>
 *
 * The flattened {@code pool_registration} certificate is therefore <b>10 or 11</b> elements. bean
 * decoded {@code pool_params} <em>positionally</em>, reading {@code pledge} as an unsigned integer
 * immediately after {@code vrf_keyhash}; against a {@code leios_key}-bearing cert that position
 * holds a 2-element <b>array</b>, so the decode threw:
 *
 * <pre>
 *   CborException: expected unsigned integer (major type 0) but found major type 4
 * </pre>
 *
 * <p><b>Live impact.</b> This decoder is on the live fold path ({@code
 * LedgerStateTracker#applyBlock} → {@code StakeDelegationCerts.fromTxBody}), so the first pv-12
 * pool-registration carrying a Leios key that landed on that net became unapplyable. The producer's
 * reorg guard rolled the chain back rather than gap-skip, re-fetched, and re-failed — 37,557
 * recorded {@code sink apply FAILED} retries pinned at slot 2222845 while the adopted tip stayed
 * frozen at 2222761 for ~58 hours, all the while forging onto a private fork.
 *
 * <p><b>Ground truth by construction</b> (no oracle): the certificates
 * below are hand-built, so every field's expected value is known without consulting an external
 * oracle. Driving them through the production decoder reproduces the live failure exactly and then
 * pins the fix.
 *
 * <p>Wire reference: {@code lode/research/leios/w30-delta.md}; upstream {@code
 * withStakePoolParamsFlatEncoding} / {@code decodeStakePoolParamsFlat} in {@code
 * cardano-ledger-core}'s {@code Cardano.Ledger.State.StakePool}.
 */
final class Regression_w30_pool_params_leios_key {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static CborReader reader(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  private static final byte[] POOL_ID = filled(28, 0xAA);
  private static final byte[] VRF = filled(32, 0xBB);
  private static final byte[] OWNER = filled(28, 0x88);

  /** BLS12-381 MinSig verification key — compressed G2, 96 bytes. */
  private static final byte[] LEIOS_PUBKEY = filled(96, 0xC1);

  /** Possession proof — compressed G1, 48 bytes. */
  private static final byte[] LEIOS_POP = filled(48, 0xD2);

  private static byte[] rewardAccount() {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE1; // key credential, testnet
    Arrays.fill(a, 1, 29, (byte) 0x44);
    return a;
  }

  /**
   * Build a single-certificate {@code certificates} array holding one {@code pool_registration}.
   *
   * @param leiosKeySlot {@code null} ⇒ the slot is absent entirely (upstream's 10-element form for
   *     a pool with no Leios key); {@code "nil"} ⇒ the slot is present as CBOR null (accepted by
   *     upstream's decoder, never emitted by its encoder); {@code "key"} ⇒ a real {@code [pubkey96,
   *     pop48]} array (the 11-element form that wedged the node).
   */
  private static byte[] poolRegistrationCert(String leiosKeySlot) {
    byte[] encodedSlot = null;
    if ("key".equals(leiosKeySlot)) {
      encodedSlot =
          new CborWriter()
              .writeArrayHeader(2)
              .writeBytes(LEIOS_PUBKEY)
              .writeBytes(LEIOS_POP)
              .toByteArray();
    } else if ("nil".equals(leiosKeySlot)) {
      encodedSlot = new CborWriter().writeNull().toByteArray();
    }
    return poolRegistrationCertWithEncodedLeiosKey(encodedSlot);
  }

  /**
   * Build the same certificate with an exact pre-encoded optional slot; {@code null} omits it.
   *
   * <p>This entry point deliberately permits malformed encodings so the negative corpus can prove
   * that the production readers reject them rather than treating every array/simple value as a
   * valid optional key.
   */
  private static byte[] poolRegistrationCertWithEncodedLeiosKey(byte[] encodedSlot) {
    int fields = encodedSlot == null ? 10 : 11;
    CborWriter w = new CborWriter().writeArrayHeader(1);
    w.writeArrayHeader(fields).writeUInt(3);
    w.writeBytes(POOL_ID).writeBytes(VRF);
    if (encodedSlot != null) {
      w.writeEncoded(encodedSlot);
    }
    w.writeUInt(1_000_000L).writeUInt(340L); // pledge, cost
    w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(50); // margin 1/50
    w.writeBytes(rewardAccount());
    w.writeArrayHeader(1).writeBytes(OWNER); // pool_owners
    w.writeArrayHeader(0); // relays
    w.writeNull(); // pool_metadata
    return w.toByteArray();
  }

  private static void assertPoolParamsIntact(TxStakeCerts c) {
    assertEquals(1, c.poolRegistrations().size(), "one pool_registration expected");
    StakeDelegationCerts.PoolRegistration reg = c.poolRegistrations().get(0);
    assertArrayEquals(POOL_ID, reg.poolId());
    assertArrayEquals(VRF, reg.vrfKeyHash());
    // Every field AFTER the optional slot must still land in the right place — a positional
    // decoder that mis-consumes leios_key would shift all of these by one.
    assertEquals(1_000_000L, reg.params().pledge());
    assertEquals(340L, reg.params().cost());
    assertEquals(Ratio.of(1, 50), reg.params().margin());
    assertEquals(Credential.keyHash(filled(28, 0x44)), reg.params().rewardAccount());
    assertEquals(List.of(Credential.keyHash(OWNER)), reg.params().owners());
  }

  @Test
  @DisplayName("pv-12 pool_registration carrying a leios_key decodes (the live magic-164 wedge)")
  void decodesElevenElementCertWithLeiosKey() {
    assertPoolParamsIntact(
        StakeDelegationCerts.decodeCertificates(reader(poolRegistrationCert("key"))));
  }

  @Test
  @DisplayName("an indefinite-length [pubkey96, pop48] leios_key decodes")
  void decodesIndefiniteLengthLeiosKey() {
    byte[] slot =
        new CborWriter()
            .beginIndefiniteArray()
            .writeBytes(LEIOS_PUBKEY)
            .writeBytes(LEIOS_POP)
            .writeBreak()
            .toByteArray();
    assertPoolParamsIntact(
        StakeDelegationCerts.decodeCertificates(
            reader(poolRegistrationCertWithEncodedLeiosKey(slot))));
  }

  @Test
  @DisplayName("pv-12 pool_registration with an explicit nil leios_key slot decodes")
  void decodesElevenElementCertWithNilLeiosKey() {
    assertPoolParamsIntact(
        StakeDelegationCerts.decodeCertificates(reader(poolRegistrationCert("nil"))));
  }

  @Test
  @DisplayName("the pre-w30 10-element pool_registration still decodes unchanged")
  void decodesTenElementCertWithoutLeiosKey() {
    assertPoolParamsIntact(
        StakeDelegationCerts.decodeCertificates(reader(poolRegistrationCert(null))));
  }

  /**
   * Wrap a {@code certificates} array as a minimal Conway transaction body {@code {0: inputs, 1:
   * outputs, 2: fee, 4: certificates}} so the SECOND positional {@code pool_params} reader — the
   * witness/deposit pass in {@link com.zw3rk.bean.ledger.conway.ConwayTx} — is exercised too.
   * Both readers sit on the live fold path; fixing only one would leave the node wedged.
   */
  private static byte[] txBodyWithCerts(byte[] certificatesArray) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0) // inputs
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(170_000L) // fee
        .writeUInt(4)
        .writeEncoded(certificatesArray) // certificates
        .toByteArray();
  }

  private static void assertMalformedLeiosKeyRejected(byte[] encodedSlot) {
    byte[] certs = poolRegistrationCertWithEncodedLeiosKey(encodedSlot);
    assertAll(
        "both live pool_params readers must reject the malformed optional key",
        () ->
            assertThrows(
                CborException.class,
                () -> StakeDelegationCerts.decodeCertificates(reader(certs)),
                "stake/pool fold reader"),
        () ->
            assertThrows(
                CborException.class,
                () -> ConwayTx.decodeBody(txBodyWithCerts(certs)),
                "witness/deposit reader"));
  }

  @Test
  @DisplayName("non-null major-type-7 values are not accepted as an absent leios_key")
  void rejectsNonNullSimpleValuesInLeiosKeySlot() {
    assertMalformedLeiosKeyRejected(new byte[] {(byte) 0xF4}); // false
    assertMalformedLeiosKeyRejected(new byte[] {(byte) 0xF5}); // true
    assertMalformedLeiosKeyRejected(new byte[] {(byte) 0xF7}); // undefined
  }

  @Test
  @DisplayName("leios_key must be exactly a two-element array")
  void rejectsWrongLeiosKeyArrayShape() {
    assertMalformedLeiosKeyRejected(
        new CborWriter().writeArrayHeader(1).writeBytes(LEIOS_PUBKEY).toByteArray());
    assertMalformedLeiosKeyRejected(
        new CborWriter()
            .writeArrayHeader(3)
            .writeBytes(LEIOS_PUBKEY)
            .writeBytes(LEIOS_POP)
            .writeBytes(new byte[] {0x01})
            .toByteArray());
    assertMalformedLeiosKeyRejected(
        new CborWriter()
            .writeArrayHeader(2)
            .writeText("not-a-verification-key")
            .writeBytes(LEIOS_POP)
            .toByteArray());
  }

  @Test
  @DisplayName("leios_key components must be bstr96 and bstr48")
  void rejectsWrongLeiosKeyComponentLengths() {
    assertMalformedLeiosKeyRejected(
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(filled(95, 0xC1))
            .writeBytes(LEIOS_POP)
            .toByteArray());
    assertMalformedLeiosKeyRejected(
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(LEIOS_PUBKEY)
            .writeBytes(filled(47, 0xD2))
            .toByteArray());
  }

  @Test
  @DisplayName("ConwayTx witness pass tolerates a leios_key cert and still requires the operator")
  void conwayTxWitnessPassDecodesLeiosKeyCert() {
    Transaction tx = ConwayTx.decodeBody(txBodyWithCerts(poolRegistrationCert("key")));
    // The operator (cold) key and every owner must still be collected as required witnesses — a
    // misaligned read would either throw or capture the wrong bytes.
    assertTrue(
        tx.requiredKeyWitnesses().stream().anyMatch(w -> Arrays.equals(w, POOL_ID)),
        "operator cold key must be a required witness");
    assertTrue(
        tx.requiredKeyWitnesses().stream().anyMatch(w -> Arrays.equals(w, OWNER)),
        "pool owner must be a required witness");
  }

  /**
   * The follow-up the tolerance commit deferred: consuming the slot keeps the fold advancing, but
   * {@code GetStakePoolParams}/{@code GetPoolState} cannot stay byte-exact against a stock node for
   * a key-bearing pool unless the key itself is carried. Capture it verbatim, exactly as {@code
   * relays}/{@code metadata} already are.
   */
  @Test
  @DisplayName("a leios_key-bearing pool_registration captures the key verbatim")
  void capturesLeiosKeyForByteExactReEmission() {
    StakeDelegationCerts.PoolRegistration reg =
        StakeDelegationCerts.decodeCertificates(reader(poolRegistrationCert("key")))
            .poolRegistrations()
            .get(0);
    byte[] expected =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(LEIOS_PUBKEY)
            .writeBytes(LEIOS_POP)
            .toByteArray();
    assertArrayEquals(
        expected,
        reg.params().rawLeiosKey().orElseThrow(),
        "the verbatim leios_key slot must survive the fold");
  }

  /**
   * An absent slot and an explicit {@code nil} are the same ledger state ({@code SNothing}) —
   * upstream's encoder emits neither, so bean must carry neither.
   */
  @Test
  @DisplayName("an absent or nil leios_key slot carries no key")
  void carriesNoLeiosKeyWhenAbsentOrNil() {
    assertTrue(
        StakeDelegationCerts.decodeCertificates(reader(poolRegistrationCert(null)))
            .poolRegistrations()
            .get(0)
            .params()
            .rawLeiosKey()
            .isEmpty(),
        "the pre-w30 10-element form carries no key");
    assertTrue(
        StakeDelegationCerts.decodeCertificates(reader(poolRegistrationCert("nil")))
            .poolRegistrations()
            .get(0)
            .params()
            .rawLeiosKey()
            .isEmpty(),
        "an explicit nil slot is SNothing, not a key");
  }

  @Test
  @DisplayName("ConwayTx witness pass is unchanged for the pre-w30 10-element cert")
  void conwayTxWitnessPassDecodesTenElementCert() {
    Transaction tx = ConwayTx.decodeBody(txBodyWithCerts(poolRegistrationCert(null)));
    assertTrue(
        tx.requiredKeyWitnesses().stream().anyMatch(w -> Arrays.equals(w, POOL_ID)),
        "operator cold key must be a required witness");
    assertTrue(
        tx.requiredKeyWitnesses().stream().anyMatch(w -> Arrays.equals(w, OWNER)),
        "pool owner must be a required witness");
  }
}
