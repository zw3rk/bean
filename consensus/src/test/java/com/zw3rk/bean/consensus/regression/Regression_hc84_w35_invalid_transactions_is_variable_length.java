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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * HC84: the {@code prototype-2026w35} {@code invalid_transactions} field is {@code encodeNullMaybe
 * encCBOR invalidIndices} over a {@code NonEmptySet Int} (cardano-ledger {@code d97c6dcaf0^} {@code
 * Dijkstra/BlockBody/Internal.hs:191-199}), a newtype over {@code Set} ({@code
 * Data/Set/NonEmpty.hs:23-25}) whose {@code encodeSet} is tag 258 plus a definite array up to 23
 * elements and an indefinite one above ({@code Binary/Encoding/Encoder.hs}). bean wrote it definite
 * at every size. The w35 generation is retired (only W42 arms), so this is the encoder's fidelity
 * only.
 */
final class Regression_hc84_w35_invalid_transactions_is_variable_length {

  private static String encoded(int n) {
    List<Integer> indices = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      indices.add(i);
    }
    return HexFormat.of().formatHex(NonSegregatedBlockBody.invalidTransactionsSet(indices).get());
  }

  /** (−) 24 indices: {@code 258(9f 00 … 17 ff)}. */
  @Test
  void twentyFourIndicesAreIndefinite() {
    assertEquals("d901029f" + uints(24) + "ff", encoded(24));
  }

  /** (+) 23 indices: {@code 258(97 00 … 16)}. */
  @Test
  void twentyThreeIndicesAreDefinite() {
    assertEquals("d9010297" + uints(23), encoded(23));
  }

  /** The canonical uints 0 … n-1: one byte below 24, {@code 18 xx} from 24. */
  private static String uints(int n) {
    StringBuilder s = new StringBuilder();
    for (int i = 0; i < n; i++) {
      s.append(i < 24 ? String.format("%02x", i) : String.format("18%02x", i));
    }
    return s.toString();
  }
}
