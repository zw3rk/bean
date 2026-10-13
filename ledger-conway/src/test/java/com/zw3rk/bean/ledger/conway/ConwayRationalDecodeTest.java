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
import java.math.BigInteger;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * {@code unit_interval = #6.30([num, den])} decodes by cardano-ledger's rules.
 *
 * <p>Upstream's real decoder is {@code decodeRational} ({@code Binary/Decoding/Decoder.hs}), which
 * at decoder version ≥ 9 (Conway) is {@code allowTag 30 >> decodeRationalWithoutTag}: the tag is
 * consumed <b>when present</b> and a <em>different</em> tag fails; the array is exactly 2 items;
 * and {@code when (d == 0) (fail "Denominator cannot be zero")}. (The tag-<em>enforcing</em> {@code
 * _decodeRationalFuture} in the same module is an unused illustration of a future upgrade — the
 * leading underscore — so it must not be mistaken for the deployed rule.)
 *
 * <p>bean had one reader per site pulling in three different directions: {@code ConwayTx} mapped a
 * zero denominator to the most operator-favourable {@code 0.0} margin, {@code RatifyThresholds}
 * <em>required</em> tag 30 (rejecting a tag-less threshold the node accepts), and every peeking
 * reader swallowed any major-6 tag. They now share {@link ConwayCbor#readRational} (or, where the
 * raw unreduced pair must be preserved, the same checks in place).
 */
final class ConwayRationalDecodeTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static CborReader reader(byte[] b) {
    return new CborReader(MemorySegment.ofArray(b));
  }

  // ---- the shared reader -----------------------------------------------------------------------

  @Test
  void acceptsTaggedAndUntaggedRationals() {
    byte[] tagged =
        new CborWriter().writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(50).toByteArray();
    byte[] untagged = new CborWriter().writeArrayHeader(2).writeUInt(1).writeUInt(50).toByteArray();
    assertEquals(Ratio.of(1, 50), ConwayCbor.readRational(reader(tagged)));
    assertEquals(
        Ratio.of(1, 50),
        ConwayCbor.readRational(reader(untagged)),
        "allowTag 30 consumes the tag only when present — a tag-less rational is accepted");
  }

  @Test
  void rejectsADifferentTag() {
    byte[] cbor =
        new CborWriter().writeTag(29).writeArrayHeader(2).writeUInt(1).writeUInt(50).toByteArray();
    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> ConwayCbor.readRational(reader(cbor)));
    assertTrue(e.getMessage().contains("rational tag 30, got 29"), e.getMessage());
  }

  @Test
  void rejectsAZeroDenominator() {
    byte[] cbor =
        new CborWriter().writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(0).toByteArray();
    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> ConwayCbor.readRational(reader(cbor)));
    assertTrue(e.getMessage().contains("denominator cannot be zero"), e.getMessage());
  }

  @Test
  void rejectsAWrongArity() {
    byte[] cbor =
        new CborWriter()
            .writeTag(30)
            .writeArrayHeader(3)
            .writeUInt(1)
            .writeUInt(50)
            .writeUInt(7)
            .toByteArray();
    assertThrows(IllegalStateException.class, () -> ConwayCbor.readRational(reader(cbor)));
  }

  @Test
  void acceptsTheIndefiniteLengthForm() {
    byte[] cbor =
        new CborWriter()
            .writeTag(30)
            .beginIndefiniteArray()
            .writeUInt(3)
            .writeUInt(4)
            .writeBreak()
            .toByteArray();
    assertEquals(Ratio.of(3, 4), ConwayCbor.readRational(reader(cbor)));
  }

  @Test
  void rejectsANegativeComponent() {
    // The CDDL is [uint, uint] and upstream's boundRational floor for both UnitInterval and
    // NonNegativeInterval is 0, so a major-1 component fails. (The uint-only readers this replaced
    // rejected it by construction; reading exact integers must not relax that.)
    byte[] cbor =
        new CborWriter().writeTag(30).writeArrayHeader(2).writeInt(-1).writeUInt(50).toByteArray();
    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> ConwayCbor.readRational(reader(cbor)));
    assertTrue(e.getMessage().contains("numerator must be a uint"), e.getMessage());
  }

  @Test
  void readsAFullUint64Denominator() {
    // positive_int spans the whole uint64 range, which a signed long cannot hold.
    byte[] cbor =
        new CborWriter()
            .writeTag(30)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeUInt(-1L) // written unsigned: 2^64-1
            .toByteArray();
    BigInteger maxWord64 = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
    assertEquals(new Ratio(BigInteger.ONE, maxWord64), ConwayCbor.readRational(reader(cbor)));
  }

  // ---- ConwayTx: the pool margin ---------------------------------------------------------------

  /** A tx body carrying one {@code pool_registration} whose margin is the given raw CBOR. */
  private static byte[] poolRegistrationBody(byte[] marginCbor) {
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
        .writeArrayHeader(10)
        .writeUInt(3) // pool_registration
        .writeBytes(filled(28, 0xA1)) // operator
        .writeBytes(filled(32, 0xA2)) // vrf
        .writeUInt(1_000_000) // pledge
        .writeUInt(340) // cost
        .writeEncoded(marginCbor) // margin
        .writeBytes(filled(29, 0xE0)) // reward account
        .writeArrayHeader(0) // owners
        .writeArrayHeader(0) // relays
        .writeNull() // pool_metadata
        .toByteArray();
  }

  private static Cert.PoolRegister onlyRegistration(byte[] body) {
    return ConwayTx.decodeBody(body).certificates().certs().stream()
        .filter(Cert.PoolRegister.class::isInstance)
        .map(Cert.PoolRegister.class::cast)
        .findFirst()
        .orElseThrow();
  }

  @Test
  void poolMarginDecodesTaggedAndRefusesUntagged() {
    byte[] tagged =
        new CborWriter().writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(50).toByteArray();
    byte[] untagged = new CborWriter().writeArrayHeader(2).writeUInt(1).writeUInt(50).toByteArray();
    assertEquals(0.02, onlyRegistration(poolRegistrationBody(tagged)).margin(), 1e-12);
    // The margin is a UnitInterval, not a bare Rational: its decoder asserts tag 30 at every
    // version (Plain.decodeRationalWithTag, BaseTypes.hs:396-403 and Plain.hs:159-161 at
    // a8202cd7f3), so the allowTag 30 of decodeRational does not apply to it (defect J1).
    byte[] body = poolRegistrationBody(untagged);
    assertThrows(IllegalStateException.class, () -> ConwayTx.decodeBody(body));
  }

  @Test
  void aPoolMarginWithAZeroDenominatorFailsTheTxDecode() {
    // The operator-favourable divergence: bean used to read this as margin 0.0 and admit the
    // registration, while cardano-node fails the whole transaction at deserialization.
    byte[] zeroDen =
        new CborWriter().writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(0).toByteArray();
    byte[] body = poolRegistrationBody(zeroDen);
    assertThrows(IllegalStateException.class, () -> ConwayTx.decodeBody(body));
  }

  // ---- RatifyThresholds: the served/proposed PParams array --------------------------------------

  private static byte[] pparamsArray(boolean tagThresholds) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 22; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(10).writeUInt(0); // protocolVersion
      } else {
        w.writeUInt(i);
      }
    }
    w.writeArrayHeader(5);
    for (int k = 1; k <= 5; k++) {
      rational(w, k, 100, tagThresholds);
    }
    w.writeArrayHeader(10);
    for (int k = 11; k <= 20; k++) {
      rational(w, k, 100, tagThresholds);
    }
    for (int i = 24; i < 31; i++) {
      w.writeUInt(i);
    }
    return w.toByteArray();
  }

  private static void rational(CborWriter w, int num, int den, boolean tagged) {
    if (tagged) {
      w.writeTag(30);
    }
    w.writeArrayHeader(2).writeUInt(num).writeUInt(den);
  }

  @Test
  void votingThresholdsDecodeWithAndWithoutTheRationalTag() {
    for (boolean tagged : new boolean[] {true, false}) {
      RatifyThresholds.VotingThresholdsView v = RatifyThresholds.decode(pparamsArray(tagged));
      assertEquals(
          0,
          v.pool().motionNoConfidence().compareTo(Ratio.of(1, 100)),
          "tagged=" + tagged + ": allowTag 30 does not require the tag");
      assertEquals(0, v.dRep().treasuryWithdrawal().compareTo(Ratio.of(20, 100)));
    }
  }

  // ---- Governance: the committee quorum (raw, unreduced pair) -----------------------------------

  /** proposal_procedures = [ [deposit, reward_account, [4, nil, [], {}, quorum], anchor] ]. */
  private static byte[] updateCommittee(byte[] quorumCbor) {
    return new CborWriter()
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(1_000_000L)
        .writeBytes(filled(29, 0xE0))
        .writeArrayHeader(5)
        .writeUInt(4)
        .writeNull()
        .writeArrayHeader(0) // removed
        .writeMapHeader(0) // added
        .writeEncoded(quorumCbor)
        .writeNull() // anchor
        .toByteArray();
  }

  @Test
  void committeeQuorumKeepsItsRawPairAndRejectsAZeroDenominator() {
    byte[] raw =
        new CborWriter().writeTag(30).writeArrayHeader(2).writeUInt(4).writeUInt(6).toByteArray();
    Governance.GovAction.UpdateCommittee action =
        (Governance.GovAction.UpdateCommittee)
            Governance.decodeProposalProcedures(reader(updateCommittee(raw))).get(0).action();
    assertEquals(
        BigInteger.valueOf(4),
        action.quorum().numerator(),
        "the raw pair is preserved (it reaches the Plutus proposal-procedures encoding)");
    assertEquals(BigInteger.valueOf(6), action.quorum().denominator());

    byte[] zeroDen =
        new CborWriter().writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(0).toByteArray();
    byte[] bad = updateCommittee(zeroDen);
    assertThrows(
        IllegalStateException.class, () -> Governance.decodeProposalProcedures(reader(bad)));
  }
}
