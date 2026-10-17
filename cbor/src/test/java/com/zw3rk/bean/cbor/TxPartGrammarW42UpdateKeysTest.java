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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.TxPartGrammar.Part;
import java.io.ByteArrayOutputStream;
import java.util.HexFormat;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A parameter-change proposal carrying keys 49–56 is refused until the wider key set is selected,
 * and a Conway decoder still refuses it then. The shapes are the rc-2026w41 update keys
 * (cardano-ledger {@code 505fa722} {@code Dijkstra/PParams.hs:1008-1121}).
 */
final class TxPartGrammarW42UpdateKeysTest {

  private static final int CONWAY = 9;
  private static final int DIJKSTRA = 12;

  /** One valid value of each new key, at the edge of its type. */
  private static final String KEYS_49_TO_56 =
      "a8 1831 1affffffff 1832 d81e82 01 1b8ac7230489e80000 1833 19ffff 1834 19ffff"
          + " 1835 f6 1836 d81e82 01 04 1837 1bffffffffffffffff 1838 1bffffffffffffffff";

  @BeforeEach
  @AfterEach
  void narrow() {
    PParamUpdateGrammar.useWiderUpdateKeys(false);
  }

  @Test
  void key49IsRefusedUntilTheWiderSetIsSelected() {
    byte[] body = body("a1 1831 00");
    TxPartGrammar.Refused refused =
        assertThrows(
            TxPartGrammar.Refused.class, () -> TxPartGrammar.check(body, Part.BODY, DIJKSTRA));
    assertTrue(refused.getMessage().contains("unknown field key"), refused.getMessage());

    PParamUpdateGrammar.useWiderUpdateKeys(true);
    assertDoesNotThrow(() -> TxPartGrammar.check(body, Part.BODY, DIJKSTRA));
    assertThrows(TxPartGrammar.Refused.class, () -> TxPartGrammar.check(body, Part.BODY, CONWAY));
  }

  @Test
  void keys49To56DecodeOnTheDijkstraWalkWhenTheWiderSetIsSelected() {
    byte[] body = body(KEYS_49_TO_56);
    assertThrows(TxPartGrammar.Refused.class, () -> TxPartGrammar.check(body, Part.BODY, DIJKSTRA));
    PParamUpdateGrammar.useWiderUpdateKeys(true);
    assertDoesNotThrow(() -> TxPartGrammar.check(body, Part.BODY, DIJKSTRA));
  }

  /** {@code {0: [], 1: [], 2: 0, 20: [[0, account, [0, nil, update, nil], ["", h32]]]}}. */
  private static byte[] body(String update) {
    return cat(
        hex("a4 0080 0180 0200 14 81 84 00"),
        cat(hex("581d e0"), new byte[28]),
        cat(hex("84 00 f6"), hex(update), hex("f6")),
        cat(hex("82 60 5820"), new byte[32]));
  }

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s.replace(" ", ""));
  }

  private static byte[] cat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.write(p, 0, p.length);
    }
    return out.toByteArray();
  }
}
