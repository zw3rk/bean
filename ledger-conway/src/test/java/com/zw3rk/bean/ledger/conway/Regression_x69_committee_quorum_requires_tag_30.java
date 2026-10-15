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
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.proposal;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.txOf;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * X69: the quorum of an {@code update_committee} action carries tag 30 at every decoder version.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}. The threshold of {@code UpdateCommittee}
 * is a {@code UnitInterval} ({@code eras/conway/impl/src/Cardano/Ledger/Conway/Governance/
 * Procedures.hs:897}, decoded at {@code :943} and {@code :969}), a {@code BoundedRatio} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:544-561}). Below decoder version 12 its
 * decoder is {@code Plain.decodeRationalWithTag} ({@code BaseTypes.hs:387-403, :417-428}), which
 * opens with {@code assertTag 30} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-161}); {@code assertTag} fails
 * with {@code "Expected tag"} when the next item is not a tag ({@code Plain.hs:180-188}). From
 * version 12 it is {@code decodeIntegralRational}, which opens with the same {@code assertTag 30}
 * ({@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:263-265}). The
 * optional tag of {@code decodeRational} ({@code allowTag 30}) is the bare {@code Rational}
 * decoder's, not this type's.
 *
 * <p>cardano-ledger-conway-1.22.1.0 has the same rule at every version: {@code
 * BaseTypes.hs:371-393} (the class default {@code fromPlainDecoder fromCBOR}, {@code
 * Decoding/DecCBOR.hs:93-97}) and the same {@code Plain.hs:159-161, :180-188}; {@code
 * Procedures.hs:827, :866}. Hand-built inputs.
 */
final class Regression_x69_committee_quorum_requires_tag_30 {

  private static final String RULE = "Plain.hs:159-161, :180-188 (assertTag 30)";

  /** A body with one proposal {@code [4, null, [], {}, quorum]}: no member removed, none added. */
  private static TailFieldFixtures.Case updateCommittee(String name, String quorumHex) {
    return new TailFieldFixtures.Case(
        name, RULE, proposal(cat(hex("8504f680a0"), hex(quorumHex)), GOOD_ANCHOR), hex("a0"));
  }

  /** One-transaction block segments, the transaction marked valid or {@code is_valid = false}. */
  private static List<byte[]> segments(TailFieldFixtures.Case c, boolean valid) {
    return List.of(
        cat(hex("81"), c.body()), cat(hex("81"), c.wits()), hex("a0"), hex(valid ? "80" : "8100"));
  }

  private static Governance.UnitInterval quorumOf(Transaction tx) {
    return ((Governance.GovAction.UpdateCommittee) tx.governanceProposals().get(0).action())
        .quorum();
  }

  /** Probe case d of X65-F1: an untagged pair, in both list forms. */
  @Test
  void anUntaggedQuorumIsRefusedAtEveryVersionAndInABlock() {
    for (String untagged : new String[] {"820102", "9f0102ff"}) {
      TailFieldFixtures.Case c = updateCommittee("untagged " + untagged, untagged);
      for (int major : new int[] {CONWAY, DIJKSTRA}) {
        assertThrows(
            TxFieldRefused.class,
            () -> ConwayTx.decodeTransaction(txOf(c), major),
            c.name() + " on the wire at major " + major);
      }
      for (boolean valid : new boolean[] {true, false}) {
        assertThrows(
            TxFieldRefused.class,
            () -> ConwayBlockBody.decode(segments(c, valid)),
            c.name() + " in a block, is_valid=" + valid + ": the block is refused");
      }
    }
  }

  /** The valid neighbour: the tagged pair, in both list forms, decodes everywhere. */
  @Test
  void aTaggedQuorumDecodes() {
    for (String tagged : new String[] {"d81e820102", "d81e9f0102ff"}) {
      TailFieldFixtures.Case c = updateCommittee("tagged " + tagged, tagged);
      for (int major : new int[] {CONWAY, DIJKSTRA}) {
        ConwayTx.DecodedTransaction wire =
            assertDoesNotThrow(
                () -> ConwayTx.decodeTransaction(txOf(c), major),
                c.name() + " on the wire at major " + major);
        assertEquals(BigInteger.ONE, quorumOf(wire.body()).numerator(), c.name());
        assertEquals(BigInteger.TWO, quorumOf(wire.body()).denominator(), c.name());
      }
      for (boolean valid : new boolean[] {true, false}) {
        ConwayBlockBody block =
            assertDoesNotThrow(
                () -> ConwayBlockBody.decode(segments(c, valid)),
                c.name() + " in a block, is_valid=" + valid);
        assertTrue(block.transactions().get(0).decoded(), c.name() + ": decoded in the block");
      }
    }
  }

  /** The neighbour that stays refused: a tag other than 30. */
  @Test
  void aDifferentTagStaysRefused() {
    TailFieldFixtures.Case c = updateCommittee("tag 29", "d81d820102");
    for (int major : new int[] {CONWAY, DIJKSTRA}) {
      assertThrows(
          RuntimeException.class,
          () -> ConwayTx.decodeTransaction(txOf(c), major),
          c.name() + " at major " + major);
    }
    assertThrows(RuntimeException.class, () -> ConwayBlockBody.decode(segments(c, true)));
  }
}
