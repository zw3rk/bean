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
package com.zw3rk.bean.commons.json;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.commons.json.BoundedJson.BoundedJsonException;
import com.zw3rk.bean.commons.json.BoundedJson.DuplicateKeyPolicy;
import com.zw3rk.bean.commons.json.BoundedJson.Limits;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Positive and negative tests for {@link BoundedJson}. */
final class BoundedJsonTest {

  // --- positive --------------------------------------------------------------------------------

  @Test
  @SuppressWarnings("unchecked")
  void parsesNestedDocumentIntoGenericTree() {
    Object v =
        BoundedJson.parse(
            "{\"jsonrpc\":\"2.0\",\"id\":7,\"ratio\":0.5,\"ok\":true,\"nil\":null,"
                + "\"list\":[1,2,{\"k\":\"v\"}]}");
    Map<String, Object> m = assertInstanceOf(Map.class, v);
    assertEquals("2.0", m.get("jsonrpc"));
    assertEquals(7L, m.get("id")); // integral → Long
    assertEquals(0.5, m.get("ratio")); // fractional → Double
    assertEquals(Boolean.TRUE, m.get("ok"));
    assertTrue(m.containsKey("nil"));
    assertNull(m.get("nil"));
    List<Object> list = (List<Object>) m.get("list");
    assertEquals(3, list.size());
    assertEquals(1L, list.get(0));
    assertEquals("v", ((Map<String, Object>) list.get(2)).get("k"));
  }

  @Test
  void parsesEmptyContainersAndUnicodeEscape() {
    assertEquals(Map.of(), BoundedJson.parse("{}"));
    assertEquals(List.of(), BoundedJson.parse("[]"));
    assertEquals("A", BoundedJson.parse("\"\\u0041\""));
  }

  @Test
  void parsesLargeIntegralAsLongAndOverflowAsDouble() {
    assertEquals(9_000_000_000_000_000_000L, BoundedJson.parse("9000000000000000000"));
    // Beyond 2^63 stays exact-ish as a double rather than overflowing a long.
    assertInstanceOf(Double.class, BoundedJson.parse("99999999999999999999999"));
  }

  @Test
  void lastWinsPolicyKeepsFinalValue() {
    Limits lenient =
        new Limits(64, 1_000_000, 100, 10_000_000, DuplicateKeyPolicy.LAST_WINS);
    Object v = BoundedJson.parse("{\"k\":1,\"k\":2}", lenient);
    Map<?, ?> m = assertInstanceOf(Map.class, v);
    assertEquals(2L, m.get("k"));
  }

  @Test
  void acceptsExactlyMaxDepth() {
    // maxDepth=3 allows three levels of container: [[[1]]].
    Limits l = new Limits(3, 100, 100, 1000, DuplicateKeyPolicy.REJECT);
    Object v = BoundedJson.parse("[[[1]]]", l);
    assertInstanceOf(List.class, v);
  }

  @Test
  void acceptsStringExactlyAtMaxLength() {
    Limits l = new Limits(4, 4, 100, 1000, DuplicateKeyPolicy.REJECT);
    assertEquals("abcd", BoundedJson.parse("\"abcd\"", l)); // length 4 == max
  }

  // --- negative: limits ------------------------------------------------------------------------

  @Test
  void rejectsNestingBeyondMaxDepth() {
    Limits l = new Limits(3, 100, 100, 1000, DuplicateKeyPolicy.REJECT);
    // Four levels of nesting exceeds maxDepth=3.
    assertThrows(BoundedJsonException.class, () -> BoundedJson.parse("[[[[1]]]]", l));
  }

  @Test
  void deeplyNestedInputDoesNotStackOverflow() {
    // Well beyond the default maxDepth — must be a clean bounded exception, never a SOE.
    String deep = "[".repeat(100_000) + "]".repeat(100_000);
    assertThrows(BoundedJsonException.class, () -> BoundedJson.parse(deep));
  }

  @Test
  void rejectsStringBeyondMaxLength() {
    Limits l = new Limits(4, 4, 100, 1000, DuplicateKeyPolicy.REJECT);
    assertThrows(BoundedJsonException.class, () -> BoundedJson.parse("\"abcde\"", l));
  }

  @Test
  void rejectsNumberBeyondMaxLength() {
    Limits l = new Limits(4, 100, 5, 1000, DuplicateKeyPolicy.REJECT);
    assertThrows(BoundedJsonException.class, () -> BoundedJson.parse("123456789", l));
  }

  @Test
  void rejectsInputBeyondMaxTotalSize() {
    Limits l = new Limits(4, 100, 100, 8, DuplicateKeyPolicy.REJECT);
    assertThrows(BoundedJsonException.class, () -> BoundedJson.parse("[1,2,3,4,5]", l));
  }

  @Test
  void rejectsDuplicateKeyByDefault() {
    assertThrows(BoundedJsonException.class, () -> BoundedJson.parse("{\"k\":1,\"k\":2}"));
  }

  // --- negative: malformed (all as BoundedJsonException) ----------------------------------------

  @Test
  void rejectsTrailingGarbage() {
    assertThrows(BoundedJsonException.class, () -> BoundedJson.parse("{} trailing"));
    assertThrows(BoundedJsonException.class, () -> BoundedJson.parse("1 2"));
  }

  @Test
  void rejectsMalformedStructures() {
    for (String bad :
        new String[] {
          "", "  ", "{", "[", "{\"k\"}", "{\"k\":}", "[1,]", "{\"k\":1,}",
          "\"unterminated", "\"\\x\"", "\"\\u12\"", "truf", "nul", "-", "{\"k\":1 \"j\":2}"
        }) {
      assertThrows(
          BoundedJsonException.class,
          () -> BoundedJson.parse(bad),
          "should reject: '" + bad + "'");
    }
  }

  // --- Limits validation -----------------------------------------------------------------------

  @Test
  void limitsRejectNonPositiveAndDepthCeiling() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new Limits(0, 10, 10, 10, DuplicateKeyPolicy.REJECT));
    assertThrows(
        IllegalArgumentException.class,
        () -> new Limits(4, 0, 10, 10, DuplicateKeyPolicy.REJECT));
    // A null policy is a null-argument bug — idiomatic NPE, not IllegalArgumentException.
    assertThrows(
        NullPointerException.class,
        () -> new Limits(4, 10, 10, 10, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new Limits(1_000_000, 10, 10, 10, DuplicateKeyPolicy.REJECT));
  }
}
