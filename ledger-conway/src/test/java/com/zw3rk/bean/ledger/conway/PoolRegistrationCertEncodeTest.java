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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link PoolRegistrationCert} — the {@code pool_registration} <b>encoder</b>, and the encode
 * boundary for the optional Leios {@code leios_key}.
 *
 * <p>bean has decoded the on-chain key since the {@code prototype-2026w30} wedge ({@link
 * com.zw3rk.bean.ledger.conway.regression.Regression_w30_pool_params_leios_key}); producing one is
 * the other half. The spec these tests hold the encoder to is the round trip: every assertion about
 * what was written is made by driving the bytes back through the <em>production</em> decoder
 * ({@link StakeDelegationCerts#decodeCertificates}, {@link PoolParameters#readOptionalLeiosKey}),
 * never by reading the encoder's own output structurally.
 *
 * <p><b>Ground truth by construction</b> (no oracle): the golden bytes below are hand-written in
 * CDDL field order, so "byte-identical" means identical to a certificate spelled out independently
 * of the encoder, not to the encoder's own idea of itself.
 */
final class PoolRegistrationCertEncodeTest {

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
  private static final byte[] OWNER_HI = filled(28, 0x99);
  private static final byte[] OWNER_LO = filled(28, 0x11);
  private static final byte[] REWARD_HASH = filled(28, 0x44);

  /** BLS12-381 min-sig verification key — compressed G2, 96 bytes. */
  private static final byte[] LEIOS_PUBKEY = filled(96, 0xC1);

  /** {@code createPossessionProofDSIGN} — one compressed G1 point, 48 bytes. */
  private static final byte[] LEIOS_POP = filled(48, 0xD2);

  /** The CIP-0164 {@code make_pop} form, {@code mu1 ‖ mu2} — 96 bytes. THE TRAP. */
  private static final byte[] CIP164_POP = filled(96, 0xD2);

  private static final long PLEDGE = 1_000_000L;
  private static final long COST = 340L;
  private static final Ratio MARGIN = Ratio.of(1, 50);
  private static final int NETWORK_ID = 0; // testnet

  /** {@code [* relay]} — a single {@code single_host_addr} with an IPv4 and no IPv6. */
  private static final byte[] RELAYS =
      new CborWriter()
          .writeArrayHeader(1)
          .writeArrayHeader(4)
          .writeUInt(0)
          .writeUInt(3001)
          .writeBytes(new byte[] {(byte) 203, 0, 113, 7})
          .writeNull()
          .toByteArray();

  /**
   * A registration with no Leios key — the 10-argument constructor takes no BLS argument at all.
   */
  private static PoolRegistrationCert baseRegistration() {
    return new PoolRegistrationCert(
        POOL_ID,
        VRF,
        PLEDGE,
        COST,
        MARGIN,
        Credential.keyHash(REWARD_HASH),
        NETWORK_ID,
        List.of(Credential.keyHash(OWNER_HI), Credential.keyHash(OWNER_LO)),
        RELAYS,
        Optional.empty());
  }

  /**
   * The certificate spelled out by hand, in CDDL field order, with the optional slot either omitted
   * (the pre-w30 10-element form) or spliced in between {@code vrf_keyhash} and {@code pledge}.
   */
  private static byte[] golden(byte[] encodedLeiosKeySlot) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(encodedLeiosKeySlot == null ? 10 : 11);
    w.writeUInt(3); // pool_registration discriminant
    w.writeBytes(POOL_ID);
    w.writeBytes(VRF);
    if (encodedLeiosKeySlot != null) {
      w.writeEncoded(encodedLeiosKeySlot);
    }
    w.writeUInt(PLEDGE);
    w.writeUInt(COST);
    w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(50);
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0; // 111 | key credential | network 0
    System.arraycopy(REWARD_HASH, 0, rewardAccount, 1, 28);
    w.writeBytes(rewardAccount);
    w.writeTag(258).writeArrayHeader(2).writeBytes(OWNER_LO).writeBytes(OWNER_HI); // set order
    w.writeEncoded(RELAYS);
    w.writeNull(); // pool_metadata
    return w.toByteArray();
  }

  private static byte[] leiosKeySlot() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeBytes(LEIOS_PUBKEY)
        .writeBytes(LEIOS_POP)
        .toByteArray();
  }

  private static byte[] certificatesArray(byte[] cert) {
    return new CborWriter().writeArrayHeader(1).writeEncoded(cert).toByteArray();
  }

  private static StakeDelegationCerts.PoolRegistration decodeOne(byte[] cert) {
    return StakeDelegationCerts.decodeCertificates(reader(certificatesArray(cert)))
        .poolRegistrations()
        .get(0);
  }

  // ---- (+) the key survives the round trip, byte-exactly
  // -----------------------------------------

  @Test
  @DisplayName("(+) a registration built WITH a key round-trips to exactly the 96/48 bytes put in")
  void keyRoundTripsThroughTheProductionDecoder() {
    PoolRegistrationCert cert = baseRegistration().withLeiosKey(LEIOS_PUBKEY, LEIOS_POP);
    StakeDelegationCerts.PoolRegistration decoded = decodeOne(cert.encode());

    byte[] slot = decoded.params().rawLeiosKey().orElseThrow();
    CborReader r = reader(slot);
    assertEquals(2, r.readArrayHeader(), "leios_key is a 2-field group");
    assertArrayEquals(
        LEIOS_PUBKEY,
        r.readByteString().toArray(ValueLayout.JAVA_BYTE),
        "the registered leios_pubkey must come back byte-for-byte");
    assertArrayEquals(
        LEIOS_POP,
        r.readByteString().toArray(ValueLayout.JAVA_BYTE),
        "the registered leios_possessionproof must come back byte-for-byte");
  }

  @Test
  @DisplayName("(+) decode(encode(x)) == x — every pool_params field survives the round trip")
  void everyFieldRoundTrips() {
    PoolRegistrationCert cert = baseRegistration().withLeiosKey(LEIOS_PUBKEY, LEIOS_POP);
    StakeDelegationCerts.PoolRegistration decoded = decodeOne(cert.encode());

    assertArrayEquals(POOL_ID, decoded.poolId());
    assertArrayEquals(VRF, decoded.vrfKeyHash());
    assertEquals(PLEDGE, decoded.params().pledge());
    assertEquals(COST, decoded.params().cost());
    assertEquals(MARGIN, decoded.params().margin());
    assertEquals(Credential.keyHash(REWARD_HASH), decoded.params().rewardAccount());
    assertEquals(
        List.of(Credential.keyHash(OWNER_LO), Credential.keyHash(OWNER_HI)),
        decoded.params().owners(),
        "pool_owners is a set: emitted in unsigned byte order, as upstream's Set serialises");
    assertArrayEquals(RELAYS, decoded.params().rawRelays().orElseThrow());
  }

  @Test
  @DisplayName("(+) re-encoding a registration read off-chain is byte-identical")
  void reEncodingADecodedRegistrationIsByteIdentical() {
    byte[] onChain = golden(leiosKeySlot());
    StakeDelegationCerts.PoolRegistration decoded = decodeOne(onChain);
    assertArrayEquals(
        onChain,
        PoolRegistrationCert.from(decoded, NETWORK_ID).encode(),
        "a certificate read off-chain must re-encode to the same bytes");
  }

  @Test
  @DisplayName("(+) re-encoding a key-less registration read off-chain is byte-identical too")
  void reEncodingADecodedKeylessRegistrationIsByteIdentical() {
    byte[] onChain = golden(null);
    assertArrayEquals(onChain, PoolRegistrationCert.from(decodeOne(onChain), NETWORK_ID).encode());
  }

  // ---- field ORDER, proven by the production decoder, not by the encoder
  // -------------------------

  @Test
  @DisplayName("the leios_key sits after vrf_keyhash and before pledge")
  void leiosKeySlotSitsBetweenVrfKeyhashAndPledge() {
    byte[] cert = baseRegistration().withLeiosKey(LEIOS_PUBKEY, LEIOS_POP).encode();

    // Walk the certificate to exactly the position the ledger's optional slot occupies, then hand
    // over to the PRODUCTION reader for that slot. If the encoder had put the key anywhere else,
    // readOptionalLeiosKey would report an absent slot (consumed == 0) and the next uint would not
    // be the pledge.
    CborReader r = reader(cert);
    assertEquals(11, r.readArrayHeader(), "the key-bearing cert is 11 elements");
    assertEquals(3, r.readUInt(), "pool_registration discriminant");
    assertArrayEquals(POOL_ID, r.readByteString().toArray(ValueLayout.JAVA_BYTE));
    assertArrayEquals(VRF, r.readByteString().toArray(ValueLayout.JAVA_BYTE));

    PoolParameters.LeiosKeySlot slot = PoolParameters.readOptionalLeiosKey(r);
    assertEquals(1, slot.consumed(), "the slot must be present at position 3");
    assertArrayEquals(leiosKeySlot(), slot.rawKey().orElseThrow());
    assertEquals(PLEDGE, r.readUInt(), "pledge must follow the slot immediately");
    assertEquals(COST, r.readUInt(), "cost must follow pledge");
  }

  // ---- (-) the encode boundary refuses the wrong proof form
  // --------------------------------------

  @Test
  @DisplayName("(-) the 96-byte CIP-0164 mu1||mu2 proof is rejected, not silently written")
  void cip164PossessionProofIsRejectedAtTheEncodeBoundary() {
    IllegalArgumentException viaCert =
        assertThrows(
            IllegalArgumentException.class,
            () -> baseRegistration().withLeiosKey(LEIOS_PUBKEY, CIP164_POP),
            "PoolRegistrationCert must refuse the CIP-0164 proof form");
    assertTrue(
        viaCert.getMessage().contains("KEYLESS"),
        "the message must name the silent failure mode, got: " + viaCert.getMessage());

    assertThrows(
        IllegalArgumentException.class,
        () -> PoolParameters.encodeLeiosKey(LEIOS_PUBKEY, CIP164_POP),
        "the shared encode boundary must refuse it too");
  }

  @Test
  @DisplayName("(-) any other wrong-length key or proof is rejected at the encode boundary")
  void wrongLengthComponentsAreRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> PoolParameters.encodeLeiosKey(filled(95, 0xC1), LEIOS_POP),
        "a 95-byte verification key must be refused");
    assertThrows(
        IllegalArgumentException.class,
        () -> PoolParameters.encodeLeiosKey(filled(192, 0xC1), LEIOS_POP),
        "the 192-byte uncompressed key must be refused");
    assertThrows(
        IllegalArgumentException.class,
        () -> PoolParameters.encodeLeiosKey(LEIOS_PUBKEY, filled(47, 0xD2)),
        "a 47-byte proof must be refused");
  }

  @Test
  @DisplayName("(-) a malformed pre-encoded leios_key slot cannot be attached either")
  void malformedRawSlotIsRejected() {
    assertThrows(
        com.zw3rk.bean.cbor.CborException.class,
        () ->
            baseRegistration()
                .withRawLeiosKey(
                    Optional.of(
                        new CborWriter()
                            .writeArrayHeader(2)
                            .writeBytes(LEIOS_PUBKEY)
                            .writeBytes(CIP164_POP)
                            .toByteArray())),
        "the raw-slot path shares the decoder's structural gate");
  }

  // ---- BEAN-ADR-20260817-14: what "byte-identical re-emission" does and does not cover
  // ----------

  /**
   * The same certificate with {@code pool_owners} spelled in one of the four shapes bean's decoder
   * tolerates. Only the first is what a Conway node's {@code encodeSet} emits.
   *
   * @param tagged prefix the owner array with the {@code 258} set tag
   * @param sorted emit the owners in unsigned byte order (else reversed)
   */
  private static byte[] goldenWithOwnerSet(boolean tagged, boolean sorted) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(10);
    w.writeUInt(3);
    w.writeBytes(POOL_ID);
    w.writeBytes(VRF);
    w.writeUInt(PLEDGE);
    w.writeUInt(COST);
    w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(50);
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(REWARD_HASH, 0, rewardAccount, 1, 28);
    w.writeBytes(rewardAccount);
    if (tagged) {
      w.writeTag(258);
    }
    w.writeArrayHeader(2);
    if (sorted) {
      w.writeBytes(OWNER_LO).writeBytes(OWNER_HI);
    } else {
      w.writeBytes(OWNER_HI).writeBytes(OWNER_LO);
    }
    w.writeEncoded(RELAYS);
    w.writeNull();
    return w.toByteArray();
  }

  /**
   * (+) The class contract, stated precisely: {@code from()} re-encodes byte-identically for a
   * registration whose {@code pool_owners} is <b>canonical</b> — {@code 258}-tagged, definite, in
   * unsigned byte order, no duplicates. That is what upstream's {@code encodeSet} emits at encoding
   * version ≥ 9 (Conway), so it is the shape of every Conway-era registration.
   */
  @Test
  @DisplayName("(+) a canonical owner set re-encodes byte-identically")
  void aCanonicalOwnerSetReEncodesByteIdentically() {
    byte[] onChain = goldenWithOwnerSet(true, true);
    assertArrayEquals(
        onChain,
        PoolRegistrationCert.from(decodeOne(onChain), NETWORK_ID).encode(),
        "the canonical shape is the one the contract covers");
  }

  /**
   * (-) And the boundary of that contract, pinned so it can never be discovered by surprise: the
   * three <em>non</em>-canonical owner-set shapes bean's decoder tolerates are re-emitted
   * <b>canonically</b>, which changes the bytes. An untagged set grows the certificate by the
   * 3-byte {@code 258} tag; an unsorted one is reordered.
   *
   * <p>This is deliberate, not a regression to fix here. {@code relays} / {@code pool_metadata} /
   * {@code leios_key} are captured verbatim because bean's models of them are lossy; {@code
   * pool_owners} is not, because this class encodes a certificate bean is about to <b>submit</b>,
   * and a Conway node's {@code encodeSet} emits the {@code 258} tag (encoding version ≥ 9 — {@code
   * lode/research/ouroboros-network/localtxsubmission-reject-reason.md}). Re-emitting a pre-Conway
   * untagged owner set verbatim into a new transaction would make bean the only node encoding that
   * shape. Legacy untagged arrays must still <em>decode</em> ({@code
   * lode/research/cbor-cddl/cbor-notes.md}) — which is exactly why the decoder tolerates what the
   * encoder normalises.
   */
  @Test
  @DisplayName("(-) a non-canonical owner set is re-emitted canonically, so the bytes change")
  void aNonCanonicalOwnerSetIsNormalisedNotPreserved() {
    byte[] canonical = goldenWithOwnerSet(true, true);

    byte[] taggedUnsorted = goldenWithOwnerSet(true, false);
    byte[] reTaggedUnsorted =
        PoolRegistrationCert.from(decodeOne(taggedUnsorted), NETWORK_ID).encode();
    assertFalse(
        Arrays.equals(taggedUnsorted, reTaggedUnsorted),
        "an unsorted owner set does NOT round-trip byte-identically");
    assertArrayEquals(reTaggedUnsorted, canonical, "it is reordered into unsigned byte order");
    assertEquals(taggedUnsorted.length, reTaggedUnsorted.length, "same length, different order");

    for (boolean sorted : new boolean[] {true, false}) {
      byte[] untagged = goldenWithOwnerSet(false, sorted);
      byte[] reUntagged = PoolRegistrationCert.from(decodeOne(untagged), NETWORK_ID).encode();
      assertFalse(
          Arrays.equals(untagged, reUntagged),
          "an untagged owner set does NOT round-trip byte-identically (sorted=" + sorted + ")");
      assertArrayEquals(reUntagged, canonical, "it gains the 258 set tag");
      assertEquals(
          untagged.length + 3, reUntagged.length, "the 258 tag is 3 bytes (0xD9 0x01 0x02)");
    }
  }

  // ---- BEAN-ADR-20260817-19: margin is a unit_interval, pool_owners is a set
  // ------------------

  private static PoolRegistrationCert withMargin(Ratio margin) {
    return new PoolRegistrationCert(
        POOL_ID,
        VRF,
        PLEDGE,
        COST,
        margin,
        Credential.keyHash(REWARD_HASH),
        NETWORK_ID,
        List.of(Credential.keyHash(OWNER_HI), Credential.keyHash(OWNER_LO)),
        RELAYS,
        Optional.empty());
  }

  /**
   * (-) {@code margin} is {@code unit_interval = #6.30([uint, uint])}. {@link Ratio} normalises the
   * denominator positive and reduces by gcd but permits a negative numerator, and {@code writeTo}
   * emits it with {@code writeInteger} — which encodes a negative as CBOR major type 1, not a uint.
   * Before the fix the compact constructor only null-checked {@code margin}, so that reached the
   * wire.
   */
  @Test
  @DisplayName("(-) a negative margin numerator cannot leave the encode boundary as major type 1")
  void negativeMarginNumeratorIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> withMargin(Ratio.of(-1, 50)),
        "a negative numerator is not a unit_interval");
    // The denominator-negative spelling normalises to the same value, so it must be refused too.
    assertThrows(
        IllegalArgumentException.class,
        () -> withMargin(Ratio.of(1, -50)),
        "Ratio moves the sign to the numerator — the check must see through that");
  }

  /** (-) {@code numerator <= denominator}: an operator cut above 100% is not a unit interval. */
  @Test
  @DisplayName("(-) a margin above 1 is rejected")
  void marginAboveOneIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> withMargin(Ratio.of(51, 50)),
        "51/50 is not a unit_interval");
  }

  /** (+) The whole legal range still encodes: 0, 1, and a normal operator cut. */
  @Test
  @DisplayName("(+) margin 0/1, 1/1 and 1/50 are still accepted and still encode as uints")
  void theLegalMarginRangeIsStillAccepted() {
    assertEquals(Ratio.of(0, 1), withMargin(Ratio.of(0, 1)).margin(), "0% is legal");
    assertEquals(Ratio.of(1, 1), withMargin(Ratio.of(1, 1)).margin(), "100% is legal");
    assertArrayEquals(
        golden(null), withMargin(MARGIN).encode(), "1/50 must still produce the same certificate");
    // Proven through the production decoder, which reads both terms with a uint decoder.
    assertEquals(Ratio.of(1, 1), decodeOne(withMargin(Ratio.of(1, 1)).encode()).params().margin());
    assertEquals(Ratio.of(0, 1), decodeOne(withMargin(Ratio.of(0, 1)).encode()).params().margin());
  }

  /**
   * (-) {@code pool_owners} is a set. {@code writeOwnerSet} sorts but does not deduplicate, so a
   * repeated owner was emitted as a {@code 258}-tagged "set" carrying the same key hash twice.
   */
  @Test
  @DisplayName("(-) a duplicated pool owner cannot be registered as a set")
  void duplicateOwnerIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new PoolRegistrationCert(
                POOL_ID,
                VRF,
                PLEDGE,
                COST,
                MARGIN,
                Credential.keyHash(REWARD_HASH),
                NETWORK_ID,
                List.of(
                    Credential.keyHash(OWNER_HI),
                    Credential.keyHash(OWNER_LO),
                    Credential.keyHash(OWNER_HI)),
                RELAYS,
                Optional.empty()),
        "a 258-tagged set must not carry a repeated key hash");
  }

  /** (+) Distinct owners — including none at all — are unaffected. */
  @Test
  @DisplayName("(+) distinct owners, and an empty owner set, are still accepted")
  void distinctOwnersAreStillAccepted() {
    assertArrayEquals(golden(null), baseRegistration().encode(), "two distinct owners, unchanged");
    assertEquals(
        0,
        new PoolRegistrationCert(
                POOL_ID,
                VRF,
                PLEDGE,
                COST,
                MARGIN,
                Credential.keyHash(REWARD_HASH),
                NETWORK_ID,
                List.of(),
                RELAYS,
                Optional.empty())
            .owners()
            .size(),
        "an empty set is legal (a pool may pledge nothing)");
  }

  // ---- BEAN-ADR-20260817-25: the slot is ONE item and nothing after it
  // ------------------------

  /**
   * (-) A well-formed {@code [bstr96, bstr48]} followed by trailing junk must be refused. Before
   * the fix {@code requireWellFormedLeiosKey} read both byte strings and returned without checking
   * {@code hasRemaining()}, so the slot validated and {@code writeTo} spliced all of it in
   * verbatim: the certificate's array header said 11 elements while the array carried 12.
   */
  @Test
  @DisplayName("(-) a leios_key slot with trailing bytes is refused, header/arity cannot disagree")
  void trailingBytesAfterTheLeiosKeySlotAreRefused() {
    byte[] slot = leiosKeySlot();
    byte[] withJunk = Arrays.copyOf(slot, slot.length + 1);
    withJunk[slot.length] = 0x18; // a further CBOR item: uint(24)'s head

    assertThrows(
        com.zw3rk.bean.cbor.CborException.class,
        () -> baseRegistration().withRawLeiosKey(Optional.of(withJunk)),
        "a slot carrying more than the [bstr96, bstr48] item must not be attachable");

    // Exhaustive on the shape that actually reaches the wire: a whole second slot appended.
    byte[] doubled = new byte[slot.length * 2];
    System.arraycopy(slot, 0, doubled, 0, slot.length);
    System.arraycopy(slot, 0, doubled, slot.length, slot.length);
    assertThrows(
        com.zw3rk.bean.cbor.CborException.class,
        () -> baseRegistration().withRawLeiosKey(Optional.of(doubled)),
        "two concatenated slots are not one slot");
  }

  /**
   * (+) The exact slot — the only shape the decoder can ever hand back — still validates, attaches,
   * and re-emits, so the trailing-byte check cannot have narrowed the accepted set.
   */
  @Test
  @DisplayName("(+) the exact [bstr96, bstr48] slot is still accepted and re-emitted unchanged")
  void theExactSlotIsStillAccepted() {
    byte[] slot = leiosKeySlot();
    byte[] cert = baseRegistration().withRawLeiosKey(Optional.of(slot)).encode();

    assertArrayEquals(golden(slot), cert, "the valid slot must still produce the same certificate");
    assertArrayEquals(
        slot,
        decodeOne(cert).params().rawLeiosKey().orElseThrow(),
        "and still round-trip through the production decoder");
  }

  /**
   * (+) The indefinite-length array form the decoder tolerates is still accepted — the new check
   * runs after the break, not instead of it.
   */
  @Test
  @DisplayName("(+) an indefinite-length leios_key slot with no trailing bytes is still accepted")
  void indefiniteSlotWithoutTrailingBytesIsStillAccepted() {
    byte[] indefinite =
        new CborWriter()
            .beginIndefiniteArray()
            .writeBytes(LEIOS_PUBKEY)
            .writeBytes(LEIOS_POP)
            .writeBreak()
            .toByteArray();
    assertTrue(
        baseRegistration().withRawLeiosKey(Optional.of(indefinite)).leiosKey().isPresent(),
        "the indefinite form the decoder tolerates must remain attachable");
  }

  // ---- (-) no key means no field
  // ------------------------------------------------------------------

  @Test
  @DisplayName("(-) a registration built WITHOUT a key is the pre-w30 10-element form, byte-exact")
  void keylessRegistrationIsUnchanged() {
    byte[] encoded = baseRegistration().encode();
    assertArrayEquals(
        golden(null),
        encoded,
        "no slot, no nil placeholder — upstream's encoder omits the field entirely");
    assertEquals(
        (byte) 0x8A, encoded[0], "a key-less pool_registration is exactly 10 CBOR elements");
    assertTrue(
        decodeOne(encoded).params().rawLeiosKey().isEmpty(),
        "the production decoder must see no key");
  }

  @Test
  @DisplayName("attaching a key inserts the slot and changes nothing else")
  void attachingAKeyInsertsOnlyTheSlot() {
    byte[] without = baseRegistration().encode();
    byte[] with = baseRegistration().withLeiosKey(LEIOS_PUBKEY, LEIOS_POP).encode();
    byte[] slot = leiosKeySlot();

    assertArrayEquals(golden(slot), with, "the key-bearing cert is the same cert plus the slot");
    assertEquals(without.length + slot.length, with.length, "only the slot is added");
    assertEquals((byte) 0x8B, with[0], "the array grows from 10 to 11 elements");
  }

  @Test
  @DisplayName("removing the key returns exactly the key-less bytes")
  void removingTheKeyRestoresTheKeylessForm() {
    PoolRegistrationCert keyed = baseRegistration().withLeiosKey(LEIOS_PUBKEY, LEIOS_POP);
    assertArrayEquals(
        baseRegistration().encode(), keyed.withRawLeiosKey(Optional.empty()).encode());
  }

  // ---- rc-2026w49: uncompressed BLS keys (cardano-ledger #6290) -------------------------------

  /**
   * The W49 tests arm a process-global generation: reset it before and after every test, the
   * established {@code LeiosPrototype} test pattern.
   */
  @BeforeEach
  @AfterEach
  void resetArmedGeneration() {
    LeiosPrototype.resetForTesting();
  }

  /** A {@code [bstr192, bstr96]} slot: the W49 {@code bls_key} form (uncompressed points). */
  private static byte[] w49KeySlot() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeBytes(filled(192, 0xC1))
        .writeBytes(filled(96, 0xD2))
        .toByteArray();
  }

  @Test
  @DisplayName("(+) W49 accepts the uncompressed [bstr192, bstr96] key form")
  void w49AcceptsTheUncompressedKeyForm() {
    LeiosPrototype.arm(LeiosPrototype.W49);
    assertEquals(192, PoolParameters.leiosPubkeySize());
    assertEquals(96, PoolParameters.leiosPossessionProofSize());
    PoolParameters.LeiosKeySlot parsed = PoolParameters.readOptionalLeiosKey(reader(w49KeySlot()));
    assertEquals(1, parsed.consumed());
    assertTrue(parsed.rawKey().isPresent(), "the W49 slot must be captured verbatim");
  }

  @Test
  @DisplayName("(-) W49 refuses the compressed [bstr96, bstr48] key form")
  void w49RefusesTheCompressedKeyForm() {
    LeiosPrototype.arm(LeiosPrototype.W49);
    assertThrows(
        com.zw3rk.bean.cbor.CborException.class,
        () -> PoolParameters.readOptionalLeiosKey(reader(leiosKeySlot())),
        "a W42 slot on a W49 chain is malformed (CDDL bytes .size 192/96)");
  }

  @Test
  @DisplayName("(-) W42 refuses the uncompressed [bstr192, bstr96] key form")
  void w42RefusesTheUncompressedKeyForm() {
    LeiosPrototype.arm(LeiosPrototype.W42);
    assertEquals(96, PoolParameters.leiosPubkeySize());
    assertEquals(48, PoolParameters.leiosPossessionProofSize());
    assertThrows(
        com.zw3rk.bean.cbor.CborException.class,
        () -> PoolParameters.readOptionalLeiosKey(reader(w49KeySlot())),
        "a W49 slot on a W42 chain is malformed (CDDL bytes .size 96/48)");
  }

  @Test
  @DisplayName("(-) W49 cannot encode: uncompressed points are not producible yet")
  void w49EncodeFailsClosed() {
    LeiosPrototype.arm(LeiosPrototype.W49);
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> PoolParameters.encodeLeiosKey(filled(192, 0xC1), filled(96, 0xD2)),
            "emitting the W42 form would forge certificates the network rejects");
    assertTrue(e.getMessage().contains("uncompressed"), e.getMessage());
  }
}
