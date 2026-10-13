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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bodyWith;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bodyWithInput;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bodyWithOutput;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.ADDR;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.CONWAY;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.Case;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.DIJKSTRA;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.GOOD_ANCHOR;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertBlockDecoded;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertBounded;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertWireAccepted;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertWireRefused;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.bodyPair;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.filled;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.h;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.proposal;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.segments;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.text;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.uint;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * One minus (the block is refused) and one plus (the in-range twin decodes in the block) for every
 * existing size check the typed-field change turned from a contained {@code IllegalStateException}
 * into a block-refusing {@link TxFieldRefused}, plus the relay-arity and indefinite-anchor cases of
 * the review. Each size is the Haskell type's, at {@code a8202cd7f3} unless noted; a wrong-size
 * fixed-width hash fails the whole block decode ({@code DecCBOR.hs:547-553}, {@code
 * packByteString}). Hand-built.
 */
final class TypedFieldBlockPathSitesTest {

  /** {@code TxId} is a 32-byte {@code SafeHash} ({@code TxIn.hs:126-131}, {@code Hashes.hs}). */
  @Test
  void anInputTransactionIdOfTheWrongSizeRefusesTheBlock() {
    for (int n : new int[] {0, 31, 33}) {
      assertBounded(
          bodyPair(
              "input transaction_id of " + n,
              "-",
              bodyWithInput(cat(hex("82"), h(32), hex("00"))),
              bodyWithInput(cat(hex("82"), h(n), hex("00")))));
    }
  }

  private static byte[] valueWith(byte[] policy, byte[] assetName) {
    // [coin, {policy => {asset_name => 1}}]
    return cat(hex("821903e8a1"), bstr(policy), hex("a1"), bstr(assetName), hex("01"));
  }

  private static byte[] legacyOutput(byte[] value) {
    return cat(hex("82"), bstr(ADDR), value);
  }

  /** {@code PolicyID = ScriptHash}, 28 bytes ({@code Mary/Value.hs:138}). */
  @Test
  void aMultiassetPolicyIdOfTheWrongSizeRefusesTheBlock() {
    for (int n : new int[] {0, 27, 29}) {
      assertBounded(
          bodyPair(
              "multiasset policy_id of " + n,
              "-",
              bodyWithOutput(legacyOutput(valueWith(filled(28, 1), filled(4, 2)))),
              bodyWithOutput(legacyOutput(valueWith(filled(n, 1), filled(4, 2))))));
    }
  }

  /**
   * {@code AssetName} is a {@code ShortByteString} of at most 32 bytes ({@code
   * Mary/Value.hs:126-134}).
   */
  @Test
  void aMultiassetAssetNameOver32BytesRefusesTheBlock() {
    assertBounded(
        bodyPair(
            "multiasset asset_name of 33",
            "-",
            bodyWithOutput(legacyOutput(valueWith(filled(28, 1), filled(32, 2)))),
            bodyWithOutput(legacyOutput(valueWith(filled(28, 1), filled(33, 2))))));
    assertBounded(
        bodyPair(
            "multiasset asset_name of 0",
            "-",
            bodyWithOutput(legacyOutput(valueWith(filled(28, 1), filled(0, 2)))),
            bodyWithOutput(legacyOutput(valueWith(filled(28, 1), filled(33, 2))))));
  }

  /**
   * {@code datum_option = [0, hash32] / [1, data]}: a {@code DataHash} is 32 bytes ({@code
   * Babbage/TxOut.hs}).
   */
  @Test
  void aDatumOptionHashOfTheWrongSizeRefusesTheBlock() {
    for (int n : new int[] {0, 31, 33}) {
      assertBounded(
          bodyPair(
              "datum_option hash of " + n,
              "-",
              bodyWithOutput(postAlonzoOutput(h(32))),
              bodyWithOutput(postAlonzoOutput(h(n)))));
    }
  }

  private static byte[] postAlonzoOutput(byte[] datumHash) {
    return cat(hex("a30058"), hex("1d"), ADDR, hex("011903e8" + "028200"), datumHash);
  }

  private static byte[] voteBody(byte[] voter, byte[] actionId) {
    return bodyWith(19, cat(hex("a1"), voter, hex("a1"), actionId, hex("8201"), GOOD_ANCHOR));
  }

  private static final byte[] ACTION_ID = cat(hex("82"), h(32), hex("00"));

  /** A voter's hash is a 28-byte key hash ({@code Governance/Procedures.hs}, {@code Voter}). */
  @Test
  void aVoterHashOfTheWrongSizeRefusesTheBlock() {
    for (int n : new int[] {0, 27, 29}) {
      assertBounded(
          bodyPair(
              "voter hash of " + n,
              "-",
              voteBody(cat(hex("8200"), h(28)), ACTION_ID),
              voteBody(cat(hex("8200"), h(n)), ACTION_ID)));
    }
  }

  /**
   * {@code GovActionId}: a 32-byte {@code TxId} and a {@code Word16} index ({@code Procedures.hs}).
   */
  @Test
  void aGovernanceActionIdOfTheWrongSizeOrIndexRefusesTheBlock() {
    byte[] voter = cat(hex("8200"), h(28));
    for (int n : new int[] {0, 31, 33}) {
      assertBounded(
          bodyPair(
              "gov action id transaction id of " + n,
              "-",
              voteBody(voter, ACTION_ID),
              voteBody(voter, cat(hex("82"), h(n), hex("00")))));
    }
    assertBounded(
        bodyPair(
            "gov action id index 65536",
            "-",
            voteBody(voter, cat(hex("82"), h(32), uint(65535))),
            voteBody(voter, cat(hex("82"), h(32), uint(65536)))));
  }

  /** A treasury withdrawal is keyed by a reward account of 29 bytes ({@code Address.hs}). */
  @Test
  void aTreasuryWithdrawalRewardAccountOfTheWrongSizeRefusesTheBlock() {
    for (int n : new int[] {0, 28, 30}) {
      assertBounded(
          bodyPair(
              "treasury withdrawal reward account of " + n,
              "-",
              proposal(treasury(rewardAccountOf(29)), GOOD_ANCHOR),
              proposal(treasury(rewardAccountOf(n)), GOOD_ANCHOR)));
    }
  }

  /**
   * A byte string of {@code n} bytes that starts with the header {@code e1} of a reward account
   * (when it has a first byte), so the pair above differs in its size alone.
   */
  private static byte[] rewardAccountOf(int n) {
    byte[] account = filled(n, 0x1c);
    if (n > 0) {
      account[0] = (byte) 0xe1;
    }
    return bstr(account);
  }

  private static byte[] treasury(byte[] account) {
    return cat(hex("8302a1"), account, hex("01f6"));
  }

  // ---- review: relay arity before the fields -----------------------------------------------

  private static byte[] twoRelays(byte[] first, byte[] second) {
    return cat(
        hex("8a03"),
        h(28),
        h(32),
        hex("0000d81e820102"),
        ConwayCborDatasetWrappers.rewardAccount(),
        hex("80"),
        hex("82"),
        first,
        second,
        hex("f6"));
  }

  /**
   * A definite relay shorter than its tag needs, followed by another relay, is refused at its arity
   * ({@code decodeRecordSum matchSize}, {@code StakePool.hs:435-449}), not by the over-read that
   * the block path would contain.
   */
  @Test
  void aShortRelayFollowedByAnotherRelayRefusesTheBlock() {
    byte[] next = cat(hex("8202"), text(3));
    byte[] full = cat(hex("8400"), uint(80), h(4), hex("f6"));
    byte[] shortRelay = cat(hex("8300"), uint(80), h(4)); // [0, port, ipv4]: 3 of 4 elements
    assertBounded(
        bodyPair(
            "short single_host_addr followed by a relay",
            "decodeRecordSum matchSize",
            TailFieldFixtures.cert(twoRelays(full, next)),
            TailFieldFixtures.cert(twoRelays(shortRelay, next))));
    byte[] shortName = cat(hex("8101")); // [1]: tag only
    assertBounded(
        bodyPair(
            "short single_host_name followed by a relay",
            "decodeRecordSum matchSize",
            TailFieldFixtures.cert(twoRelays(cat(hex("8301f6"), text(3)), next)),
            TailFieldFixtures.cert(twoRelays(shortName, next))));
  }

  // ---- review: an indefinite anchor with excess terms --------------------------------------

  private static byte[] voteWithAnchor(byte[] anchor) {
    return bodyWith(
        19, cat(hex("a1"), cat(hex("8200"), h(28)), hex("a1"), ACTION_ID, hex("8201"), anchor));
  }

  /** From decoder version 12 an indefinite record holds its fields before the break. */
  @Test
  void anIndefiniteAnchorWithExcessTermsIsRefusedAtVersion12() {
    byte[] ok = cat(hex("9f"), text(2), h(32), hex("ff"));
    byte[] excess = cat(hex("9f"), text(2), h(32), hex("00ff"));
    var good = new Case("indefinite anchor", "-", voteWithAnchor(ok), hex("a0"));
    var bad =
        new Case("indefinite anchor with excess terms", "-", voteWithAnchor(excess), hex("a0"));
    assertWireAccepted(good, DIJKSTRA);
    assertWireRefused(bad, DIJKSTRA);
  }

  /**
   * Below decoder version 12 a record is framed header-first, {@code 9f ff f1 ... fk}; the ordinary
   * indefinite form with an excess term is refused ("Excess terms in array"), and so is the block.
   */
  @Test
  void anIndefiniteAnchorWithExcessTermsIsRefusedAtVersion9() {
    byte[] headerFirst = cat(hex("9fff"), text(2), h(32));
    byte[] excess = cat(hex("9f"), text(2), h(32), hex("00ff"));
    var good = new Case("header-first anchor", "-", voteWithAnchor(headerFirst), hex("a0"));
    var bad =
        new Case("indefinite anchor with excess terms", "-", voteWithAnchor(excess), hex("a0"));
    assertWireAccepted(good, CONWAY);
    assertBlockDecoded(good);
    assertWireRefused(bad, CONWAY);
    assertThrows(RuntimeException.class, () -> ConwayBlockBody.decode(segments(bad)));
  }
}
