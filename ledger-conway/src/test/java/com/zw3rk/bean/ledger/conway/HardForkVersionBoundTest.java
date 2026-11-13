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
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.CONWAY;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.DIJKSTRA;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.GOOD_ANCHOR;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertBlockDecoded;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertBlockRefused;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertBounded;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertWireAccepted;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertWireRefused;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.bodyPair;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.proposal;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.uint;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import org.junit.jupiter.api.Test;

/**
 * The protocol version of a {@code hard_fork_initiation} is read by {@code decodeProtVer @era}: the
 * major is at most 13 in every era ({@code MaxVersion}; T1 union rule) and the minor is a {@code
 * Natural} below decoder version 12 and a {@code Word32} from it ({@code BaseTypes.hs:212, :253-263}; {@code
 * Binary/Version.hs:63, :111-115}; {@code Internal/Definition/Era.hs:132-133, :140-141}). The era
 * is the decoder version of the caller: the verdict path passes it; the fold, archive and snapshot
 * readers accept up to the widest era (13), because the verdict has already applied the era's
 * bound. Hand-built; mirrors {@code conway:gov_action/invalid-zap-1/00002-2ebb7c16923b8bf0}.
 */
final class HardForkVersionBoundTest {

  private static final String W = "conway:gov_action/invalid-zap-1/00002-2ebb7c16923b8bf0";

  private static byte[] hardFork(long major, long minor) {
    return proposal(cat(hex("8301f682"), uint(major), uint(minor)), GOOD_ANCHOR);
  }

  @Test
  void aMajorAboveTheEraBoundIsRefused() {
    // 16: out of range in every era
    assertBounded(bodyPair("hard fork major 16", W, hardFork(12, 0), hardFork(16, 0)));
    assertBounded(bodyPair("hard fork major 14", W, hardFork(12, 0), hardFork(14, 0)));
    assertBounded(bodyPair("hard fork major 2^40", W, hardFork(12, 0), hardFork(1L << 40, 0)));
  }

  /** Pinned conway-1.22.1.0 admits major 13 (Binary/Version.hs:63) at every decoder version. */
  @Test
  void majorThirteenIsValidInEveryEra() {
    var pair = bodyPair("hard fork major 13", W, hardFork(12, 0), hardFork(13, 0));
    assertWireAccepted(pair.bad(), CONWAY);
    assertWireAccepted(pair.bad(), DIJKSTRA);
    assertBlockDecoded(pair.bad());
    assertDoesNotThrow(() -> ConwayBlockBody.decodeNonSegregated(nonSegregated(pair.bad()), 12));
    assertDoesNotThrow(() -> ConwayBlockBody.decodeNonSegregated(nonSegregated(pair.bad()), 9));
  }

  /** The minor is a Natural below decoder 12 (BaseTypes.hs:241), a Word32 from 12. */
  @Test
  void aMinorAbove2To32IsANaturalBelowDecoder12() {
    var two32 = bodyPair("minor 2^32", W, hardFork(12, 0), hardFork(12, 1L << 32)).bad();
    var two63 = bodyPair("minor 2^63", W, hardFork(12, 0), hardFork(12, 1L << 63)).bad();
    // positive bignums beyond Word64: 2^64 (nine bytes) and 2^72 (ten bytes)
    var two64 = bodyPair("minor 2^64", W, hardFork(12, 0), bignumMinor(9)).bad();
    var two72 = bodyPair("minor 2^72", W, hardFork(12, 0), bignumMinor(10)).bad();
    for (var c : new TailFieldFixtures.Case[] {two32, two63, two64, two72}) {
      assertWireAccepted(c, CONWAY);
      assertWireRefused(c, DIJKSTRA); // Word32 at decoder version 12
    }
    assertBlockDecoded(two32);
    assertBlockDecoded(two72);
  }

  @Test
  void aNegativeMinorIsRefusedInEveryEra() {
    byte[] neg = proposal(cat(hex("8301f682"), uint(12), hex("20")), GOOD_ANCHOR); // minor -1
    var c = bodyPair("minor -1", W, hardFork(12, 0), neg).bad();
    assertWireRefused(c, CONWAY);
    assertWireRefused(c, DIJKSTRA);
    assertBlockRefused(c);
  }

  @Test
  void theWord32MinorBoundHoldsAtDecoder12() {
    var max32 = bodyPair("minor 2^32-1", W, hardFork(12, 0), hardFork(12, 0xFFFF_FFFFL)).bad();
    assertWireAccepted(max32, CONWAY);
    assertWireAccepted(max32, DIJKSTRA);
    var c = bodyPair("minor 2^32", W, hardFork(12, 0), hardFork(12, 1L << 32)).bad();
    assertWireRefused(c, DIJKSTRA);
  }

  /** A hard fork to 12 whose minor is the bignum {@code 2^(8*(len-1))}: tag 2 over {@code len}. */
  private static byte[] bignumMinor(int len) {
    byte[] mag = new byte[len];
    mag[0] = 1;
    return proposal(
        cat(hex("8301f682"), uint(12), hex("c2"), hex(String.format("%02x", 0x40 + len)), mag),
        GOOD_ANCHOR);
  }

  /**
   * The fold, archive and snapshot readers accept the widest era and never drop a verdict-valid
   * body.
   */
  @Test
  void theArchiveReaderAcceptsEveryVersionAnyEraAdmits() {
    for (long major : new long[] {12, 13}) {
      byte[] body =
          ConwayTx.decodeTransaction(
                  TailFieldFixtures.txOf(
                      bodyPair("fork " + major, W, hardFork(major, 7), hardFork(major, 7)).ok()),
                  DIJKSTRA)
              .rawBody();
      Governance.TxGovernance gov = Governance.fromTxBody(body);
      assertEquals(1, gov.proposals().size());
    }
  }

  private static byte[] nonSegregated(TailFieldFixtures.Case c) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeNull()
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeEncoded(c.body())
        .writeEncoded(c.wits())
        .writeNull()
        .writeNull()
        .writeNull()
        .toByteArray();
  }
}
