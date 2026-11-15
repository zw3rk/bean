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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * HC37 — the CBOR skipper ({@code BuiltinCbor.skipCborValue}, fast and walk-counting paths)
 * recursed into the chunks of an indefinite-length byte string with the generic value skipper, so
 * it accepted a nested indefinite chunk ({@code 5f 5f ...}) and a chunk of another major type
 * ({@code 5f 01 ff}). The leaf decoder ({@code decodeCborByteString}, the PLT-8 fix) and upstream
 * cborg both refuse these: an indefinite byte string is a run of DEFINITE byte-string chunks (RFC
 * 8949 §3.2.3). The skip-based {@code unListData}/{@code unMapData} therefore split such a
 * container into children while {@code unBData} on the same leaf failed.
 *
 * <p>Not reachable from chain data (flat constants go through {@code PlutusDataValidator}, ledger
 * datums/redeemers through {@code PlutusDataGrammar}); reachable through the text parser's bean-only
 * {@code (con data #hex)} form. Oracle: bean's own leaf decoder.
 */
final class Regression_hc37_skipper_rejects_malformed_bytestring_chunks {

  private static byte[] hex(String h) {
    return HexFormat.of().parseHex(h.replace(" ", ""));
  }

  private static UplcAst.Const eval(UplcAst.BuiltinFunction f, String cbor) {
    return Builtins.evaluateBuiltin(f, List.of(new UplcAst.Const.DataValue(hex(cbor))));
  }

  /** Malformed leaves, each refused by decodeCborByteString. */
  private static final List<String> BAD_LEAVES =
      List.of(
          "5f 5f 4100 ff ff", // nested indefinite chunk
          "5f 01 ff", // a chunk that is an unsigned integer
          "5f 80 ff"); // a chunk that is an array

  private static void runBoth(Runnable r) {
    // Fast path (production: walkNodes == null) and the walk-counting path.
    r.run();
    long[] saved = BuiltinCbor.walkNodes;
    BuiltinCbor.walkNodes = new long[1];
    try {
      r.run();
    } finally {
      BuiltinCbor.walkNodes = saved;
    }
  }

  @Test
  void theLeafDecoderRefusesEveryBadLeaf() {
    for (String leaf : BAD_LEAVES) {
      assertThrows(
          RuntimeException.class,
          () -> eval(UplcAst.BuiltinFunction.UN_B_DATA, leaf),
          () -> "unBData must refuse " + leaf);
    }
  }

  @Test
  void unListDataOverABadLeafFailsLikeUnBData() {
    runBoth(
        () -> {
          for (String leaf : BAD_LEAVES) {
            assertThrows(
                RuntimeException.class,
                () -> eval(UplcAst.BuiltinFunction.UN_LIST_DATA, "81 " + leaf),
                () -> "unListData over a definite list must refuse " + leaf);
            assertThrows(
                RuntimeException.class,
                () -> eval(UplcAst.BuiltinFunction.UN_LIST_DATA, "9f " + leaf + " ff"),
                () -> "unListData over an indefinite list must refuse " + leaf);
          }
        });
  }

  @Test
  void unMapDataOverABadLeafFailsLikeUnBData() {
    runBoth(
        () -> {
          for (String leaf : BAD_LEAVES) {
            assertThrows(
                RuntimeException.class,
                () -> eval(UplcAst.BuiltinFunction.UN_MAP_DATA, "a1 00 " + leaf),
                () -> "unMapData must refuse the value " + leaf);
            assertThrows(
                RuntimeException.class,
                () -> eval(UplcAst.BuiltinFunction.UN_MAP_DATA, "a1 " + leaf + " 00"),
                () -> "unMapData must refuse the key " + leaf);
          }
        });
  }

  @Test
  void wellFormedIndefiniteLeavesStillSplit() {
    runBoth(
        () -> {
          for (String leaf : List.of("5f 4100 4101 ff", "5f ff", "5f 5802 0001 ff")) {
            var list =
                (UplcAst.Const.ProtoList) eval(UplcAst.BuiltinFunction.UN_LIST_DATA, "81 " + leaf);
            assertEquals(1, list.elements().size(), () -> "one element for " + leaf);
            var b =
                (UplcAst.Const.ByteStringValue)
                    Builtins.evaluateBuiltin(
                        UplcAst.BuiltinFunction.UN_B_DATA, List.of(list.elements().get(0)));
            assertArrayEquals(
                BuiltinCbor.decodeCborByteString(hex(leaf)),
                b.bytes(),
                () -> "the element of " + leaf + " decodes to the concatenation");
          }
        });
  }
}
