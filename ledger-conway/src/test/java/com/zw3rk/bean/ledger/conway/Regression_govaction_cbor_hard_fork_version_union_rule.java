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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.ACTION_ID;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.CONWAY;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.DIJKSTRA;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.GOOD_ANCHOR;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertBlockDecoded;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertBlockRefused;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertWireAccepted;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertWireRefused;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.proposal;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.uint;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * The 20 Conway {@code gov_action} divergences of the CBOR dataset at pin {@code 4fd977b2}
 * (acknowledged {@code ACCEPTED} in {@code
 * conformance/cbor-dataset/acknowledged/conway/gov_action.txt}). Every one is a {@code
 * hard_fork_initiation} whose protocol version the dataset's generating ledger ({@code 6176e413},
 * like bean's pin {@code a8202cd7f3}) refuses and the relays' release ({@code
 * cardano-ledger-conway-1.22.1.0}, cardano-node 11.0.1) accepts:
 *
 * <ul>
 *   <li>at {@code 6176e413} {@code pvMinor} is a {@code Word32} ({@code BaseTypes.hs:211,
 *       :243-244}: {@code "expected word32"}) and {@code decodeProtVer @era} bounds the major at
 *       {@code succ (ProtVerHigh ConwayEra)} = 12 ({@code BaseTypes.hs:253-263}, used by {@code
 *       Procedures.hs:940, :956});
 *   <li>at {@code conway-1.22.1.0} {@code pvMinor} is a {@code Natural} below decoder version 12
 *       ({@code BaseTypes.hs:209, :240-247}) and the action reads its version with plain {@code
 *       decCBOR} ({@code Procedures.hs:863}), whose major is bounded only by {@code MaxVersion} 13
 *       ({@code Binary/Version.hs:63, :111-127}).
 * </ul>
 *
 * Under the owner's rule of 2026-10-13 (accept what either revision accepts) bean takes the union,
 * which commit {@code 54cf61649} implemented ({@code Governance.readProtocolVersion}). These tests
 * pin that union on the mempool/TxSubmission decoder ({@code ConwayTx.decodeTransaction(tx,
 * major)}), the block decoder ({@code ConwayBlockBody.decode}) and the fold reader ({@code
 * Governance.fromTxBody}), and pin what both revisions refuse. One case per group of the 20; each
 * cites a sample it mirrors. Hand-built: no dataset byte is used.
 */
final class Regression_govaction_cbor_hard_fork_version_union_rule {

  /** {@code 2^(8*(len-1))} as a positive bignum: tag 2 over {@code len} bytes {@code 01 00 ..}. */
  private static byte[] bignum(int len) {
    byte[] mag = new byte[len];
    mag[0] = 1;
    return cat(hex("c2"), hex(String.format("%02x", 0x40 + len)), mag);
  }

  private static BigInteger pow256(int len) {
    return BigInteger.ONE.shiftLeft(8 * (len - 1));
  }

  /** {@code [1, prev, [major, minor]]}, the record and the version both definite. */
  private static byte[] hardFork(byte[] prev, byte[] major, byte[] minor) {
    return proposal(cat(hex("8301"), prev, hex("82"), major, minor), GOOD_ANCHOR);
  }

  /** {@code [_ 1, prev, [_ major, minor]]}, the record and the version both indefinite. */
  private static byte[] hardForkIndefinite(byte[] prev, byte[] major, byte[] minor) {
    return proposal(
        cat(hex("9f01"), prev, hex("9f"), major, minor, hex("ff"), hex("ff")), GOOD_ANCHOR);
  }

  private static final byte[] NO_PREV = hex("f6");

  private static TailFieldFixtures.Case caseOf(String name, String mirrors, byte[] body) {
    return new TailFieldFixtures.Case(name, mirrors, body, hex("a0"));
  }

  /**
   * Accepted by the Conway mempool and block decoders and carried exactly by the fold reader; the
   * Dijkstra decoder (decoder version 12, where both revisions read a {@code Word32} minor) refuses
   * it when the minor exceeds {@code Word32}.
   */
  private static void assertUnionAccepted(
      TailFieldFixtures.Case c, long major, BigInteger minor, boolean word32Minor) {
    assertWireAccepted(c, CONWAY);
    assertBlockDecoded(c);
    if (word32Minor) {
      assertWireAccepted(c, DIJKSTRA);
    } else {
      assertWireRefused(c, DIJKSTRA);
    }
    Governance.TxGovernance gov = Governance.fromTxBody(c.body());
    assertEquals(1, gov.proposals().size(), c.name());
    var action = (Governance.GovAction.HardForkInitiation) gov.proposals().get(0).action();
    assertEquals(major, action.protocolVersion().major(), c.name() + ": major");
    assertEquals(minor, action.protocolVersion().exactMinor(), c.name() + ": exact minor");
  }

  /** Minor a bignum beyond Word64, definite (15 of the 20 have a bignum minor). */
  @Test
  void bignumMinorIsANaturalBelowDecoder12() {
    var c =
        caseOf(
            "minor 2^64 bignum",
            "conway:gov_action/invalid-zap-1/00039-af5d9e5dd4e4f6b1",
            hardFork(NO_PREV, uint(5), bignum(9)));
    assertUnionAccepted(c, 5, pow256(9), false);
  }

  /** Bignum minor inside an indefinite action record and an indefinite version record. */
  @Test
  void bignumMinorInIndefiniteRecords() {
    var c =
        caseOf(
            "indefinite, minor 2^88 bignum",
            "conway:gov_action/invalid-zap-1/00124-30b6eca064758d6c",
            hardForkIndefinite(NO_PREV, uint(1), bignum(12)));
    assertUnionAccepted(c, 1, pow256(12), false);
  }

  /** Bignum minor behind a previous governance action id. */
  @Test
  void bignumMinorWithAPreviousAction() {
    var c =
        caseOf(
            "prev id, minor 2^72 bignum",
            "conway:gov_action/invalid-zap-1/00519-1002ec47e38c5ee1",
            hardFork(ACTION_ID, uint(11), bignum(10)));
    assertUnionAccepted(c, 11, pow256(10), false);
  }

  /** Minor a 64-bit unsigned head above Word32. */
  @Test
  void word64MinorIsANaturalBelowDecoder12() {
    long minor = (1L << 46) + 12345;
    var c =
        caseOf(
            "minor 2^46+12345",
            "conway:gov_action/invalid-zap-1/00380-b1f761ce242701e9",
            hardForkIndefinite(NO_PREV, uint(4), uint(minor)));
    assertUnionAccepted(c, 4, BigInteger.valueOf(minor), false);
  }

  /** Major 13 with a Word32 minor: refused at 6176e413 only by the major bound of 12. */
  @Test
  void majorThirteenWithAWord32Minor() {
    long minor = 0xF000_0000L;
    var c =
        caseOf(
            "major 13, minor 0xF0000000",
            "conway:gov_action/invalid-zap-1/00157-30ef105cc350a1c1",
            hardFork(NO_PREV, uint(13), uint(minor)));
    assertUnionAccepted(c, 13, BigInteger.valueOf(minor), true);
  }

  /** Major 13 and a 64-bit minor: both 6176e413 bounds at once. */
  @Test
  void majorThirteenWithAWord64Minor() {
    long minor = 1L << 48;
    var c =
        caseOf(
            "major 13, minor 2^48",
            "conway:gov_action/invalid-zap-2/00152-6771fd4e5b1e0e65",
            hardForkIndefinite(NO_PREV, uint(13), uint(minor)));
    assertUnionAccepted(c, 13, BigInteger.valueOf(minor), false);
  }

  /** Major 13, a bignum minor and a previous action. */
  @Test
  void majorThirteenWithABignumMinorAndAPreviousAction() {
    var c =
        caseOf(
            "prev id, major 13, minor 2^176 bignum",
            "conway:gov_action/invalid-zap-3/00187-4114e9856ecfcfbe",
            hardFork(ACTION_ID, uint(13), bignum(23)));
    assertUnionAccepted(c, 13, pow256(23), false);
  }

  // ---- what both revisions refuse: the union is not wider than either ---------------------

  /**
   * Major 14 is above {@code MaxVersion} 13 in both revisions ({@code mkVersion32}), whatever the
   * minor.
   */
  @Test
  void majorFourteenIsRefusedWithABignumMinor() {
    var c = caseOf("major 14, bignum minor", "both refuse", hardFork(NO_PREV, uint(14), bignum(9)));
    assertWireRefused(c, CONWAY);
    assertWireRefused(c, DIJKSTRA);
    assertBlockRefused(c);
  }

  /** A negative bignum is not a {@code Natural} ({@code decodeNatural}) nor a {@code Word32}. */
  @Test
  void aNegativeBignumMinorIsRefused() {
    byte[] negative = cat(hex("c349"), hex("010000000000000000")); // -1 - 2^64
    var c = caseOf("minor -1-2^64", "both refuse", hardFork(NO_PREV, uint(5), negative));
    assertWireRefused(c, CONWAY);
    assertWireRefused(c, DIJKSTRA);
    assertBlockRefused(c);
  }

  /** A bignum over a chunked byte string: cborg's {@code decodeInteger} reads definite only. */
  @Test
  void aBignumOverAChunkedStringIsRefused() {
    byte[] chunked = hex("c25f4101480000000000000000ff"); // tag 2 over (_ h'01', h'00..00')
    var c = caseOf("minor bignum, chunked", "both refuse", hardFork(NO_PREV, uint(5), chunked));
    assertWireRefused(c, CONWAY);
    assertBlockRefused(c);
  }

  /** A minor that is not an integer at all. */
  @Test
  void aTextMinorIsRefused() {
    var c = caseOf("minor text", "both refuse", hardFork(NO_PREV, uint(5), hex("6161")));
    assertWireRefused(c, CONWAY);
    assertWireRefused(c, DIJKSTRA);
    assertBlockRefused(c);
  }
}
