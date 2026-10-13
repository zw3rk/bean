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
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.GOOD_ANCHOR;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.anchor;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertBounded;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.bodyPair;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.h;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.poolCert;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.proposal;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.uint;

import org.junit.jupiter.api.Test;

/**
 * Pins for defects that were closed in passing, so that reverting the fix turns a test red (X6).
 *
 * <ul>
 *   <li>A9: a relay discriminant is a {@code Word32} compared whole; a tag whose low 32 bits are 0,
 *       1 or 2 is not that variant. {@code decodeRecordSum "StakePoolRelay"} reads the tag and
 *       fails {@code invalidKey} on anything but 0, 1, 2 ({@code State/StakePool.hs:435-449} at
 *       {@code a8202cd7f3}).
 *   <li>C10: {@code protocol_param_update} keys 10 (rho) and 11 (tau) are {@code UnitInterval}s, at
 *       most 1 ({@code Conway/PParams.hs}, {@code ppuTauL}/{@code ppuRhoL} typed {@code StrictMaybe
 *       UnitInterval}).
 *   <li>S1: the url of a proposal's and a constitution's anchor is {@code Text}, not bytes ({@code
 *       BaseTypes.hs:679-686}; {@code Procedures.hs:559-571, :1036-1046}).
 * </ul>
 */
final class ClosedFieldPinsTest {

  /** single_host_addr {@code [tag, nil port, ipv4, nil]} with the given encoded tag. */
  private static byte[] ipv4RelayWithTag(byte[] tag) {
    return cat(hex("84"), tag, hex("f6"), h(4), hex("f6"));
  }

  @Test
  void aRelayTagWhoseLow32BitsAreZeroIsNotSingleHostAddr() {
    assertBounded(
        bodyPair(
            "relay tag 2^32",
            "State/StakePool.hs:435-449 invalidKey",
            poolCert(ipv4RelayWithTag(uint(0))),
            poolCert(ipv4RelayWithTag(uint(1L << 32)))));
    // 2^63 reads as Long.MIN_VALUE, whose low 32 bits are also 0
    assertBounded(
        bodyPair(
            "relay tag 2^63",
            "State/StakePool.hs:435-449 invalidKey",
            poolCert(ipv4RelayWithTag(uint(0))),
            poolCert(ipv4RelayWithTag(hex("1b8000000000000000")))));
  }

  @Test
  void aRelayTagWhoseLow32BitsAreOneOrTwoIsNotThatVariant() {
    assertBounded(
        bodyPair(
            "relay tag 2^32+2",
            "State/StakePool.hs:435-449 invalidKey",
            poolCert(cat(hex("8202"), TailFieldFixtures.text(9))),
            poolCert(cat(hex("82"), uint((1L << 32) + 2), TailFieldFixtures.text(9)))));
  }

  /** {@code ProposalProcedure} holding a parameter change of the given {@code {key: value}}. */
  private static byte[] paramChange(byte[] update) {
    return proposal(cat(hex("8400f6"), update, hex("f6")), GOOD_ANCHOR);
  }

  @Test
  void aTreasuryCutAboveOneIsRefused() {
    assertBounded(
        bodyPair(
            "protocol_param_update key 11 = 3/2",
            "UnitInterval (ppuTauL)",
            paramChange(hex("a10bd81e820101")),
            paramChange(hex("a10bd81e820302"))));
  }

  @Test
  void aProposalAnchorUrlIsTextNotBytes() {
    assertBounded(
        bodyPair(
            "proposal anchor url as a byte string",
            "Url is Text (BaseTypes.hs:679-686)",
            proposal(TailFieldFixtures.INFO_ACTION, GOOD_ANCHOR),
            proposal(TailFieldFixtures.INFO_ACTION, anchor(h(2), h(32)))));
  }

  @Test
  void aConstitutionAnchorUrlIsTextNotBytes() {
    assertBounded(
        bodyPair(
            "constitution anchor url as a byte string",
            "Url is Text (BaseTypes.hs:679-686)",
            proposal(cat(hex("8305f682"), GOOD_ANCHOR, hex("f6")), GOOD_ANCHOR),
            proposal(cat(hex("8305f682"), anchor(h(2), h(32)), hex("f6")), GOOD_ANCHOR)));
  }
}
