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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.HardForkPParams.AlonzoGenesisParams;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * N35: the Alonzo per-word price is a {@code Word64} Coin and is divided by eight as an unsigned
 * number.
 *
 * <p>The rule: {@code coinsPerUTxOWordToCoinsPerUTxOByte (CoinPerWord (Coin c)) = CoinPerByte .
 * CompactCoin $ fromIntegral (c `div` 8)} ({@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/PParams.hs:391-392} at {@code a8202cd7f3}; the same
 * lines at 390-391 in {@code cardano-ledger-conway-1.22.1.0}). {@code c} is an Integer read from a
 * {@code Word64}, so 2^63 divides to 2^60.
 */
final class Regression_n35_alonzo_word_price_divides_unsigned {

  /** An Alonzo array with slot 17 replaced by {@code word}, written as an unsigned integer. */
  private static byte[] alonzoWithWordPrice(long word) {
    CborWriter sh = new CborWriter(128).writeArrayHeader(18);
    for (int i = 0; i < 9; i++) {
      sh.writeUInt(i + 1); // 0..8 plain uints
    }
    for (int i = 0; i < 4; i++) {
      sh.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(10); // 9..12 rationals
    }
    sh.writeArrayHeader(1).writeUInt(0); // 13 extraEntropy
    sh.writeUInt(7).writeUInt(0).writeUInt(1_000_000).writeUInt(340_000_000); // 14..17
    AlonzoGenesisParams g =
        new AlonzoGenesisParams(
            34482,
            HardForkPParams.emptyCostModels(),
            Ratio.of(577, 10000),
            Ratio.of(721, 10000000),
            10_000_000L,
            10_000_000_000L,
            50_000_000L,
            40_000_000_000L,
            5000L,
            150L,
            3L);
    byte[] alonzo = HardForkPParams.maryToAlonzo(sh.toByteArray(), g);
    CborReader r = new CborReader(MemorySegment.ofArray(alonzo));
    long n = r.readArrayHeader();
    CborWriter w = new CborWriter(256).writeArrayHeader(n);
    for (long i = 0; i < n; i++) {
      long start = r.position();
      r.skipValue();
      if (i == 17) {
        w.writeUInt(word);
      } else {
        w.writeEncoded(r.copyBytes(start, r.position()));
      }
    }
    return w.toByteArray();
  }

  private static long perByte(byte[] babbage) {
    CborReader r = new CborReader(MemorySegment.ofArray(babbage));
    long n = r.readArrayHeader();
    List<byte[]> slots = new ArrayList<>();
    for (long i = 0; i < n; i++) {
      long start = r.position();
      r.skipValue();
      slots.add(r.copyBytes(start, r.position()));
    }
    return new CborReader(MemorySegment.ofArray(slots.get(15))).readUInt();
  }

  /** (-) 2^63 per word is 2^60 per byte; the signed division gave 2^64 - 2^60. */
  @Test
  void aWordPriceAboveTwoToTheSixtyThreeDividesUnsigned() {
    assertEquals(
        1L << 60, perByte(HardForkPParams.alonzoToBabbage(alonzoWithWordPrice(Long.MIN_VALUE))));
    assertEquals(
        Long.divideUnsigned(-1L, 8),
        perByte(HardForkPParams.alonzoToBabbage(alonzoWithWordPrice(-1L))));
  }

  /** (+) The mainnet value keeps its result, rounded down. */
  @Test
  void theMainnetWordPriceStillDividesToFourThousandThreeHundredTen() {
    assertEquals(4310L, perByte(HardForkPParams.alonzoToBabbage(alonzoWithWordPrice(34482))));
  }
}
