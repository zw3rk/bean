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
package com.zw3rk.bean.cbor;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * LF4 (w41 step 7a): the {@code protocol_param_update} keys 49-56 of rc-2026w41, read only under
 * the rc-2026w41 rules.
 *
 * <p>The rule, cardano-ledger {@code 505fa72260632fca6df33e18e18719730bf9a460} (rc-2026w41), {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs}: {@code ppuTag} 49 {@code
 * perasMinCandidateBlockAge} ({@code :1016}, a {@code SlotInterval}, the {@code Word32} newtype of
 * cardano-base {@code c1e1ed8d} {@code cardano-slotting/src/Cardano/Slotting/Slot.hs:56-57}, its
 * {@code DecCBOR} derived, {@code libs/cardano-ledger-binary/.../Decoding/DecCBOR.hs:667}); 50
 * {@code perasHealingFactor} ({@code :1030}, {@code PositiveInterval}); 51 {@code perasCertBoost}
 * and 52 {@code perasTargetCommitteeSize} ({@code :1044}, {@code :1058}, {@code Word16}); 53 {@code
 * perasBootstrapRound} ({@code :1072-1079}, a {@code StrictMaybe Word32} whose update codec is
 * {@code decodeNullStrictMaybe}: {@code null} or the value, {@code Decoding/Decoder.hs:625-632});
 * 54 {@code perasQuorumThresholdSafetyMargin} ({@code :1091}, {@code UnitInterval}); 55 {@code
 * refInputsCostPerMultiAssetPolicy} ({@code :1105}, {@code Coin}, {@code decodeWord64}, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:108-112}); 56 {@code
 * refInputsCostPerDatumByte} ({@code :1119}, {@code CoinPerByte} over {@code CompactForm Coin}, a
 * {@code Word64}, {@code Coin.hs:193-194, :220-222}). The decoder is {@code DecCBOR (PParamsUpdate
 * era)}, {@code libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:264-301}. The CDDL
 * agrees ({@code eras/dijkstra/impl/cddl/data/dijkstra.cddl:728-735}).
 *
 * <p>Neither tree bean follows on its public networks has these keys: the pin {@code a8202cd7f3}
 * ends at {@code ppuTag = 48} ({@code PParams.hs:866}), the relays' {@code
 * cardano-ledger-conway-1.22.1.0} at 37 ({@code :507}). So the w36 rules keep refusing them.
 */
final class PParamUpdateGrammarW41Test {

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s.replace(" ", ""));
  }

  /** What a sink saw: {@code key=value} for a word, {@code key=n/d} for a ratio. */
  private static List<String> read(PParamUpdateGrammar.Rules rules, String update) {
    List<String> seen = new ArrayList<>();
    CborReader r = new CborReader(MemorySegment.ofArray(hex(update)));
    PParamUpdateGrammar.read(
        r,
        rules,
        new PParamUpdateGrammar.Sink() {
          @Override
          public void word(long key, long value) {
            seen.add(key + "=" + Long.toUnsignedString(value));
          }

          @Override
          public void ratio(long key, BigInteger numerator, BigInteger denominator) {
            seen.add(key + "=" + numerator + "/" + denominator);
          }
        });
    assertFalse(r.hasRemaining(), "the reader stops just past the update");
    return seen;
  }

  /** One valid value of each new key, at the edge of its type. */
  private static Map<String, String> valid() {
    Map<String, String> m = new LinkedHashMap<>();
    m.put("49 SlotInterval 2^32-1", "a1 1831 1affffffff");
    m.put("50 PositiveInterval 1/10^19", "a1 1832 d81e82 01 1b8ac7230489e80000");
    m.put("51 Word16 65535", "a1 1833 19ffff");
    m.put("52 Word16 65535", "a1 1834 19ffff");
    m.put("53 null", "a1 1835 f6");
    m.put("53 Word32 2^32-1", "a1 1835 1affffffff");
    m.put("54 UnitInterval 1/4", "a1 1836 d81e82 01 04");
    m.put("55 Coin 2^64-1", "a1 1837 1bffffffffffffffff");
    m.put("56 CoinPerByte 2^64-1", "a1 1838 1bffffffffffffffff");
    return m;
  }

  /** (+) Every new key decodes under the rc-2026w41 rules, at the edge of its type. */
  @Test
  void theRc2026w41RulesReadEveryNewKey() {
    for (Map.Entry<String, String> e : valid().entrySet()) {
      for (PParamUpdateGrammar.Rules rules :
          List.of(PParamUpdateGrammar.Rules.DIJKSTRA_W41, PParamUpdateGrammar.Rules.STORED_W41)) {
        assertDoesNotThrow(() -> read(rules, e.getValue()), e.getKey());
      }
    }
  }

  /** (+) The sink sees each value as its type reads it; {@code null} reports nothing. */
  @Test
  void theSinkSeesTheTypedValues() {
    assertEquals(
        List.of(
            "49=4294967295",
            "50=1/10000000000000000000",
            "51=65535",
            "52=7",
            "54=1/4",
            "55=18446744073709551615",
            "56=44"),
        read(
            PParamUpdateGrammar.Rules.DIJKSTRA_W41,
            "a8 1831 1affffffff 1832 d81e82 01 1b8ac7230489e80000 1833 19ffff 1834 07"
                + " 1835 f6 1836 d81e82 02 08 1837 1bffffffffffffffff 1838 182c"));
  }

  /** (-) Each value outside its type is refused under the rc-2026w41 rules. */
  @Test
  void aValueOutsideItsTypeIsRefused() {
    Map<String, String> m = new LinkedHashMap<>();
    m.put("49 = 2^32 (SlotInterval is a Word32)", "a1 1831 1b0000000100000000");
    m.put("49 = -1", "a1 1831 20");
    m.put("50 = 0/1 (below the positive bound)", "a1 1832 d81e82 00 01");
    m.put("50 = 1/(10^19+1) (below the positive bound)", "a1 1832 d81e82 01 1b8ac7230489e80001");
    m.put("50 without tag 30", "a1 1832 82 01 01");
    m.put("51 = 65536 (Word16)", "a1 1833 1a00010000");
    m.put("52 = 65536 (Word16)", "a1 1834 1a00010000");
    m.put("53 = [] (the array's maybe, not the update's null)", "a1 1835 80");
    m.put("53 = [7]", "a1 1835 81 07");
    m.put("53 = 2^32 (Word32)", "a1 1835 1b0000000100000000");
    m.put("53 = undefined", "a1 1835 f7");
    m.put("54 = 5/4 (above one)", "a1 1836 d81e82 05 04");
    m.put("54 = 1/0", "a1 1836 d81e82 01 00");
    m.put("55 = -1", "a1 1837 20");
    m.put("56 = -1", "a1 1838 20");
    m.put("56 = a bignum", "a1 1838 c249010000000000000000");
    m.put("key 57", "a1 1839 00");
    m.put("key 53 twice", "a2 1835 f6 1835 01");
    for (Map.Entry<String, String> e : m.entrySet()) {
      for (PParamUpdateGrammar.Rules rules :
          List.of(PParamUpdateGrammar.Rules.DIJKSTRA_W41, PParamUpdateGrammar.Rules.STORED_W41)) {
        assertThrows(
            TxPartGrammar.Refused.class, () -> read(rules, e.getValue()), e.getKey() + " " + rules);
      }
    }
  }

  /** (-, the w36 neighbour) Without the rc-2026w41 rules every new key is still unknown. */
  @Test
  void theW36RulesStillRefuseEveryNewKey() {
    for (Map.Entry<String, String> e : valid().entrySet()) {
      for (PParamUpdateGrammar.Rules rules :
          List.of(
              PParamUpdateGrammar.Rules.CONWAY,
              PParamUpdateGrammar.Rules.DIJKSTRA,
              PParamUpdateGrammar.Rules.STORED,
              PParamUpdateGrammar.Rules.forDecoderVersion(12),
              PParamUpdateGrammar.Rules.forDecoderVersion(12, false))) {
        TxPartGrammar.Refused refused =
            assertThrows(
                TxPartGrammar.Refused.class,
                () -> read(rules, e.getValue()),
                e.getKey() + " " + rules);
        assertTrue(refused.getMessage().contains("unknown field key"), refused.getMessage());
      }
    }
  }

  /** (+, the w36 neighbour) A w36 update reads the same under the rc-2026w41 rules. */
  @Test
  void aW36UpdateReadsTheSameUnderTheRc2026w41Rules() {
    String w36 = "a4 02 1a00016000 0a d81e82 03 1903e8 1824 01 1826 f6";
    assertEquals(
        read(PParamUpdateGrammar.Rules.DIJKSTRA, w36),
        read(PParamUpdateGrammar.Rules.DIJKSTRA_W41, w36));
    assertEquals(
        read(PParamUpdateGrammar.Rules.STORED, w36),
        read(PParamUpdateGrammar.Rules.STORED_W41, w36));
  }

  /**
   * The selection: the rc-2026w41 rules only for decoder version 12 on an rc-2026w41 network; a
   * Conway decoder has no Dijkstra keys at any generation.
   */
  @Test
  void theRulesAreSelectedByVersionAndGeneration() {
    assertSame(
        PParamUpdateGrammar.Rules.DIJKSTRA_W41,
        PParamUpdateGrammar.Rules.forDecoderVersion(12, true));
    assertSame(
        PParamUpdateGrammar.Rules.DIJKSTRA, PParamUpdateGrammar.Rules.forDecoderVersion(12, false));
    assertSame(
        PParamUpdateGrammar.Rules.CONWAY, PParamUpdateGrammar.Rules.forDecoderVersion(9, true));
    assertSame(PParamUpdateGrammar.Rules.DIJKSTRA, PParamUpdateGrammar.Rules.forDecoderVersion(12));
  }
}
