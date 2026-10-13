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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.PParamUpdateGrammar;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.RatifyThresholds;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.DRepVotingThresholds;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.PoolVotingThresholds;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.VotingThresholdsView;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Q14: a voting-threshold group is a record of exactly five (pool) or ten (DRep) thresholds, in
 * either length form, and the indefinite form ends at its break.
 *
 * <p>The rule. {@code DecCBOR PoolVotingThresholds} is {@code decodeRecordNamed
 * "PoolVotingThresholds" (const 5)} over five fields, and {@code DecCBOR DRepVotingThresholds} the
 * same with {@code (const 10)} over ten (cardano-ledger {@code a8202cd7f3} {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:367-375, :520-533}). {@code
 * decodeRecordNamed} is {@code decodeListLikeT}: {@code decodeListLenOrIndef}, the fields, then
 * {@code matchSize} on a definite length, or {@code decodeBreakOr} on an indefinite one, which
 * fails with {@code "Excess terms in array"} when the next item is not the break ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:644-658, :681-699}).
 * {@code cardano-ledger-conway-1.22.1.0}, the relays' revision, has the same text ({@code
 * PParams.hs:365-373, :518-531}; {@code Decoder.hs:619-633, :656-674}).
 *
 * <p>The path. The transaction gate ({@link PParamUpdateGrammar}) takes a group in the indefinite
 * form, the proposal keeps the bytes of its update, {@link Enact#applyParameterChange} writes the
 * bytes of the group into slot 22 or 23 of the served array, and {@link RatifyThresholds#decode}
 * reads that slot for the next proposal it judges. That reader took the fixed number of thresholds
 * and left the break of the pool group to be read as the head of the DRep group.
 */
final class Regression_q14_threshold_group_is_a_record_closed_by_its_break {

  private static final HexFormat HEX = HexFormat.of();

  /**
   * {@code count} thresholds {@code #6.30([k, 100])} for {@code k} from {@code from} up; {@code k}
   * stays below 24, an unsigned integer of one byte.
   */
  private static String thresholds(int from, int count) {
    if (from < 0 || from + count > 24) {
      throw new IllegalArgumentException("numerators 0 to 23 only");
    }
    StringBuilder items = new StringBuilder();
    for (int k = from; k < from + count; k++) {
      items.append("d81e82").append(String.format("%02x", k)).append("1864");
    }
    return items.toString();
  }

  /** The items in a definite array that declares {@code declared} of them. */
  private static String definite(int declared, String items) {
    return String.format("%02x", 0x80 + declared) + items;
  }

  /** The items in an indefinite array, closed by a break. */
  private static String indefinite(String items) {
    return "9f" + items + "ff";
  }

  /** The five pool thresholds 1/100 .. 5/100 and the ten DRep thresholds 11/100 .. 20/100. */
  private static final String POOL_ITEMS = thresholds(1, 5);

  private static final String DREP_ITEMS = thresholds(11, 10);

  private static final PoolVotingThresholds POOL =
      new PoolVotingThresholds(
          Ratio.of(1, 100), Ratio.of(2, 100), Ratio.of(3, 100), Ratio.of(4, 100), Ratio.of(5, 100));

  private static final DRepVotingThresholds DREP =
      new DRepVotingThresholds(
          Ratio.of(11, 100),
          Ratio.of(12, 100),
          Ratio.of(13, 100),
          Ratio.of(14, 100),
          Ratio.of(15, 100),
          Ratio.of(16, 100),
          Ratio.of(17, 100),
          Ratio.of(18, 100),
          Ratio.of(19, 100),
          Ratio.of(20, 100));

  /**
   * A 31-field Conway parameters array at protocol 10.0 with the given groups in slot 22 ({@code
   * pool_voting_thresholds}) and slot 23 ({@code drep_voting_thresholds}); every other field {@code
   * i} is the unsigned integer {@code i}.
   */
  private static byte[] pparams(String poolGroup, String dRepGroup) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(10).writeUInt(0); // protocol_version
      } else if (i == 22) {
        w.writeEncoded(HEX.parseHex(poolGroup));
      } else if (i == 23) {
        w.writeEncoded(HEX.parseHex(dRepGroup));
      } else {
        w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }

  /** The defect: the break of an indefinite pool group was read as the head of the DRep group. */
  @Test
  void anIndefinitePoolGroupEndsAtItsBreak() {
    VotingThresholdsView read =
        RatifyThresholds.decode(pparams(indefinite(POOL_ITEMS), definite(10, DREP_ITEMS)));

    assertEquals(POOL, read.pool());
    assertEquals(DREP, read.dRep());
  }

  /** Both groups in the indefinite form. */
  @Test
  void bothGroupsInTheIndefiniteFormAreRead() {
    VotingThresholdsView read =
        RatifyThresholds.decode(pparams(indefinite(POOL_ITEMS), indefinite(DREP_ITEMS)));

    assertEquals(POOL, read.pool());
    assertEquals(DREP, read.dRep());
  }

  /**
   * The path the bytes arrive on: the gate takes the update at the Conway decoder version, the
   * enactment writes the groups into the served array, and the next read of that array returns the
   * enacted thresholds.
   */
  @Test
  void anEnactedUpdateWithIndefiniteGroupsIsReadAtTheNextProposal() {
    byte[] update =
        HEX.parseHex(
            "a2"
                + ("1819" + indefinite(POOL_ITEMS)) // 25: pool_voting_thresholds
                + ("181a" + indefinite(DREP_ITEMS))); // 26: drep_voting_thresholds
    PParamUpdateGrammar.read(
        new CborReader(MemorySegment.ofArray(update)),
        PParamUpdateGrammar.Rules.CONWAY,
        new PParamUpdateGrammar.Sink() {});

    byte[] enacted =
        Enact.applyParameterChange(
            pparams(definite(5, thresholds(6, 5)), definite(10, thresholds(1, 10))), update);
    VotingThresholdsView read = RatifyThresholds.decode(enacted);

    assertEquals(POOL, read.pool());
    assertEquals(DREP, read.dRep());
  }

  /**
   * An indefinite group is closed by the break right after its last threshold: an eleventh item in
   * the DRep group is {@code "Excess terms in array"}. The first ten were taken and the rest left.
   */
  @Test
  void anIndefiniteDRepGroupWithAnEleventhItemIsRefused() {
    byte[] array = pparams(definite(5, POOL_ITEMS), indefinite(thresholds(11, 11)));

    assertThrows(RuntimeException.class, () -> RatifyThresholds.decode(array));
  }

  /** A definite group declares its size: eleven is not ten ({@code matchSize}). */
  @Test
  void aDefiniteDRepGroupOfElevenIsRefused() {
    byte[] array = pparams(definite(5, POOL_ITEMS), definite(11, thresholds(11, 11)));

    assertThrows(RuntimeException.class, () -> RatifyThresholds.decode(array));
  }

  /** The valid neighbour: the definite form of five and ten reads as before. */
  @Test
  void definiteGroupsReadAsBefore() {
    VotingThresholdsView read =
        RatifyThresholds.decode(pparams(definite(5, POOL_ITEMS), definite(10, DREP_ITEMS)));

    assertEquals(POOL, read.pool());
    assertEquals(DREP, read.dRep());
  }

  /** The valid neighbour: an indefinite DRep group after a definite pool group reads as before. */
  @Test
  void anIndefiniteDRepGroupAfterADefinitePoolGroupReadsAsBefore() {
    VotingThresholdsView read =
        RatifyThresholds.decode(pparams(definite(5, POOL_ITEMS), indefinite(DREP_ITEMS)));

    assertEquals(POOL, read.pool());
    assertEquals(DREP, read.dRep());
  }

  /** A pool group of any other size stays refused, in either length form. */
  @Test
  void aPoolGroupOfTheWrongSizeIsStillRefused() {
    String four = thresholds(1, 4);
    String six = thresholds(1, 6);
    for (String poolGroup :
        new String[] {definite(4, four), definite(6, six), indefinite(four), indefinite(six)}) {
      byte[] array = pparams(poolGroup, definite(10, DREP_ITEMS));

      assertThrows(RuntimeException.class, () -> RatifyThresholds.decode(array), poolGroup);
    }
  }

  /** A DRep group short of ten stays refused, in either length form. */
  @Test
  void aDRepGroupShortOfTenIsStillRefused() {
    String nine = thresholds(11, 9);
    for (String dRepGroup : new String[] {definite(9, nine), indefinite(nine)}) {
      byte[] array = pparams(definite(5, POOL_ITEMS), dRepGroup);

      assertThrows(RuntimeException.class, () -> RatifyThresholds.decode(array), dRepGroup);
    }
  }
}
