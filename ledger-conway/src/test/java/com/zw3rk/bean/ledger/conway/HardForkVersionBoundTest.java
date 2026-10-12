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
 * major is at most {@code succ (ProtVerHigh era)} (Conway 12, Dijkstra 13; {@code MaxVersion} is
 * 13) and the minor is a {@code Word32} ({@code BaseTypes.hs:212, :253-263}; {@code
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

  @Test
  void majorThirteenIsValidOnlyInDijkstra() {
    var pair = bodyPair("hard fork major 13", W, hardFork(12, 0), hardFork(13, 0));
    assertWireRefused(pair.bad(), CONWAY);
    assertWireAccepted(pair.bad(), DIJKSTRA);
    assertBlockRefused(pair.bad());
    // a Dijkstra non-segregated block body reads the version at decoder version 12
    assertDoesNotThrow(() -> ConwayBlockBody.decodeNonSegregated(nonSegregated(pair.bad()), 12));
    org.junit.jupiter.api.Assertions.assertThrows(
        TxFieldRefused.class,
        () -> ConwayBlockBody.decodeNonSegregated(nonSegregated(pair.bad()), 9));
  }

  @Test
  void aMinorAbove2To32MinusOneIsRefused() {
    assertBounded(
        bodyPair("hard fork minor 2^32", W, hardFork(12, 0xFFFF_FFFFL), hardFork(12, 1L << 32)));
    assertBlockDecoded(
        bodyPair("minor 2^32-1", W, hardFork(12, 0xFFFF_FFFFL), hardFork(12, 0)).ok());
    assertBlockRefused(bodyPair("minor 2^63", W, hardFork(12, 0), hardFork(12, 1L << 63)).bad());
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
