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
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.GOOD_ANCHOR;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.INFO_ACTION;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.KEY_CRED;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.anchor;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertBounded;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.bodyPair;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.cert;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.h;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.proposal;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.text;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.vote;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The governance {@code anchor} on the verdict path: a {@code Url} is text of at most 128 bytes
 * ({@code BaseTypes.hs:679-686}, decoder version 9; 64 below), the data hash is a 32-byte {@code
 * SafeHash} ({@code :991-1012}); a proposal's and a constitution's anchor is not optional ({@code
 * Procedures.hs:559-571, :1036-1046}); a vote's and a DRep or committee certificate's anchor is
 * {@code anchor / nil} ({@code Procedures.hs:487-497}; {@code Conway/TxCert.hs:747-763}). The
 * archive readers ({@code Governance.fromTxBody}) keep their leniency: a byte-string url there is
 * decoded, nothing throws on stored data. Hand-built; mirrors {@code
 * conway:voting_procedure/invalid-zap-1/00024-09ad2ae4ae101979}, {@code
 * conway:voting_procedure/invalid-zap-1/00084-a118f041a54d34bd}, {@code
 * conway:proposal_procedure/invalid-zap-1/00070-90660cc268b188f6} and {@code
 * dijkstra:certificate/invalid-zap-1/00032-ed23234c7ae6b0bc}.
 */
final class AnchorBoundsTest {

  private static final String VOTE = "conway:voting_procedure/invalid-zap-1/00024-09ad2ae4ae101979";
  private static final String PROPOSAL =
      "conway:proposal_procedure/invalid-zap-1/00070-90660cc268b188f6";
  private static final String CERT = "dijkstra:certificate/invalid-zap-1/00032-ed23234c7ae6b0bc";

  @Test
  void aVoteAnchorUrlOver128BytesIsRefused() {
    assertBounded(
        bodyPair(
            "vote anchor url 129",
            VOTE,
            vote(anchor(text(128), h(32))),
            vote(anchor(text(129), h(32)))));
  }

  @Test
  void theUrlBoundCountsUtf8BytesNotCharacters() {
    byte[] twoByteChars64 = new CborWriter().writeText("é".repeat(64)).toByteArray();
    byte[] over = new CborWriter().writeText("é".repeat(64) + "a").toByteArray();
    assertBounded(
        bodyPair(
            "vote anchor url of 128 UTF-8 bytes",
            VOTE,
            vote(anchor(twoByteChars64, h(32))),
            vote(anchor(over, h(32)))));
  }

  @Test
  void anAnchorDataHashOfTheWrongSizeIsRefused() {
    assertBounded(
        bodyPair(
            "vote anchor hash 16",
            "conway:voting_procedure/invalid-zap-1/00084-a118f041a54d34bd",
            vote(GOOD_ANCHOR),
            vote(anchor(text(2), h(16)))));
    assertBounded(
        bodyPair(
            "proposal anchor hash 13",
            PROPOSAL,
            proposal(INFO_ACTION, GOOD_ANCHOR),
            proposal(INFO_ACTION, anchor(text(2), h(13)))));
    assertBounded(
        bodyPair(
            "proposal anchor url 129",
            "conway:proposal_procedure/invalid-zap-2/00032-879e71d38c82c28b",
            proposal(INFO_ACTION, anchor(text(128), h(32))),
            proposal(INFO_ACTION, anchor(text(129), h(32)))));
  }

  @Test
  void theUrlIsTextOnTheVerdictPath() {
    assertBounded(
        bodyPair(
            "vote anchor url as a byte string",
            "Url is Text (BaseTypes.hs:679-686)",
            vote(GOOD_ANCHOR),
            vote(anchor(h(2), h(32)))));
  }

  @Test
  void aProposalOrConstitutionAnchorIsNotOptional() {
    assertBounded(
        bodyPair(
            "proposal anchor nil",
            "Procedures.hs:559-571",
            proposal(INFO_ACTION, GOOD_ANCHOR),
            proposal(INFO_ACTION, hex("f6"))));
    assertBounded(
        bodyPair(
            "constitution anchor nil",
            "Procedures.hs:1036-1046",
            proposal(cat(hex("8305f682"), GOOD_ANCHOR, hex("f6")), GOOD_ANCHOR),
            proposal(cat(hex("8305f682"), hex("f6"), hex("f6")), GOOD_ANCHOR)));
    assertBounded(
        bodyPair(
            "constitution anchor hash 31",
            "dijkstra:gov_action/invalid-zap-1/00030-4f6673286c09ed13",
            proposal(cat(hex("8305f682"), GOOD_ANCHOR, hex("f6")), GOOD_ANCHOR),
            proposal(cat(hex("8305f682"), anchor(text(2), h(31)), hex("f6")), GOOD_ANCHOR)));
  }

  @Test
  void aVoteAnchorMayStillBeNil() {
    TailFieldFixtures.assertWireAccepted(
        new TailFieldFixtures.Case("vote anchor nil", "-", vote(hex("f6")), hex("a0")),
        TailFieldFixtures.CONWAY);
  }

  @Test
  void theCertificateAnchorsAreBounded() {
    assertBounded(
        bodyPair(
            "reg_drep_cert anchor url 129",
            "dijkstra:certificate/invalid-zap-2/00048-c459fc15c47246f5",
            cert(cat(hex("8410"), KEY_CRED, hex("00"), anchor(text(128), h(32)))),
            cert(cat(hex("8410"), KEY_CRED, hex("00"), anchor(text(129), h(32))))));
    assertBounded(
        bodyPair(
            "reg_drep_cert anchor hash 8",
            "dijkstra:certificate/invalid-zap-1/00091-4a01420848233c38",
            cert(cat(hex("8410"), KEY_CRED, hex("00"), GOOD_ANCHOR)),
            cert(cat(hex("8410"), KEY_CRED, hex("00"), anchor(text(2), h(8))))));
    assertBounded(
        bodyPair(
            "resign_committee_cold anchor hash 13",
            CERT,
            cert(cat(hex("830f"), KEY_CRED, GOOD_ANCHOR)),
            cert(cat(hex("830f"), KEY_CRED, anchor(text(2), h(13))))));
    assertBounded(
        bodyPair(
            "resign_committee_cold anchor url 129",
            "dijkstra:certificate/invalid-zap-1/00088-ccb9da2cb09865f9",
            cert(cat(hex("830f"), KEY_CRED, anchor(text(128), h(32)))),
            cert(cat(hex("830f"), KEY_CRED, anchor(text(129), h(32))))));
  }

  /** Certificate 18 never read its anchor: any item was accepted in its slot. */
  @Test
  void theAnchorSlotOfUpdateDrepIsRead() {
    assertBounded(
        bodyPair(
            "update_drep_cert anchor is an integer",
            "(anchor slot dropped)",
            cert(cat(hex("8312"), KEY_CRED, GOOD_ANCHOR)),
            cert(cat(hex("8312"), KEY_CRED, hex("07")))));
    assertBounded(
        bodyPair(
            "update_drep_cert anchor hash 31",
            "(anchor slot dropped)",
            cert(cat(hex("8312"), KEY_CRED, GOOD_ANCHOR)),
            cert(cat(hex("8312"), KEY_CRED, anchor(text(2), h(31))))));
    TailFieldFixtures.assertWireAccepted(
        new TailFieldFixtures.Case(
            "update_drep_cert anchor nil",
            "-",
            cert(cat(hex("8312"), KEY_CRED, hex("f6"))),
            hex("a0")),
        TailFieldFixtures.CONWAY);
  }

  /** The archive readers (fold, snapshot, archive) stay lenient: stored data is read, not gated. */
  @Test
  void theArchiveReadersKeepTheirLeniency() {
    byte[] body = bodyWith(19, voteMap(anchor(h(2), h(5))));
    Governance.TxGovernance gov = assertDoesNotThrow(() -> Governance.fromTxBody(body));
    List<Cert.Anchor> anchors =
        gov.voteAnchors().values().stream().flatMap(m -> m.values().stream()).toList();
    assertEquals(1, anchors.size(), "a byte-string url and a 5-byte hash are archived as given");
  }

  /**
   * The public body re-read ({@code ConwayTx.decodeBody(body, preConway)}: the folds, projections
   * and replays) reads governance by the archive rules; the verdict readers are strict.
   */
  @Test
  void theBodyReReadIsLenientWhereTheVerdictReadersAreNot() {
    byte[] nilAnchor = proposal(INFO_ACTION, hex("f6"));
    assertDoesNotThrow(() -> ConwayTx.decodeBody(nilAnchor, false));
    assertDoesNotThrow(() -> ConwayTx.decodeBody(nilAnchor, false, ConwayTx.BodyLevel.TOP_LEVEL));
    org.junit.jupiter.api.Assertions.assertThrows(
        TxFieldRefused.class,
        () -> ConwayTx.decodeBody(nilAnchor, false, ConwayTx.BodyLevel.TOP_LEVEL, 9));
    org.junit.jupiter.api.Assertions.assertThrows(
        TxFieldRefused.class,
        () -> ConwayTx.decodeBody(nilAnchor, false, ConwayTx.BodyLevel.TOP_LEVEL, 12));
  }

  private static byte[] voteMap(byte[] anchor) {
    return cat(
        hex("a1"),
        TailFieldFixtures.VOTER,
        hex("a1"),
        TailFieldFixtures.ACTION_ID,
        hex("8201"),
        anchor);
  }
}
