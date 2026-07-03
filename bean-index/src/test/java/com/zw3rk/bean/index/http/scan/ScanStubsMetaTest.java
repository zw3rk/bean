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
package com.zw3rk.bean.index.http.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.index.http.JsonParser;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Unit-level behaviour of the opt-in per-response stub annotation {@link ScanStubs#withMeta} (task
 * &nbsp;#74, response shape (a)). {@code ?meta=stubs} on ⇒ a namespaced {@code _meta.stubbed}
 * object listing exactly the top-level fields THIS response emitted as null <em>and</em> that are
 * registered stub leaves of the resource, each mapped to its reason; off ⇒ the body is returned
 * byte-identical (no {@code _meta}).
 */
final class ScanStubsMetaTest {

  /** A pool-shaped body: one registered stub null, one served field, one non-registered null. */
  private static String poolBody() {
    return Json.obj()
        .str("poolId", "pool1abc")
        .num("cost", 340L) // served ⇒ never reported
        .nul("liveStake") // a registered POOL stub leaf ⇒ reported when null
        .nul("lifetimeRewards") // a served-when-wired fallback null ⇒ NOT a documented stub
        .build();
  }

  @Test
  void metaOffReturnsTheBodyByteIdentical() {
    String body = poolBody();
    // Same reference back — the cardanoscan default shape is untouched without ?meta=stubs.
    assertSame(body, ScanStubs.withMeta(false, ScanStubs.POOL, body));
  }

  @Test
  @SuppressWarnings("unchecked")
  void metaOnListsExactlyTheNullRegisteredLeaves() {
    String annotated = ScanStubs.withMeta(true, ScanStubs.POOL, poolBody());
    Map<String, Object> root = (Map<String, Object>) JsonParser.parse(annotated);

    // The original fields survive unchanged.
    assertEquals("pool1abc", root.get("poolId"));
    assertEquals(340L, root.get("cost"));
    assertTrue(root.containsKey("liveStake") && root.get("liveStake") == null);

    Map<String, Object> meta = (Map<String, Object>) root.get("_meta");
    Map<String, Object> stubbed = (Map<String, Object>) meta.get("stubbed");
    // Exactly the null registered leaf, mapped to its reason.
    assertTrue(stubbed.containsKey("liveStake"), stubbed.toString());
    assertTrue(((String) stubbed.get("liveStake")).contains("served"), stubbed.toString());
    // A served field and a non-registered fallback null are NOT reported.
    assertFalse(stubbed.containsKey("cost"), stubbed.toString());
    assertFalse(stubbed.containsKey("lifetimeRewards"), stubbed.toString());
    assertEquals(1, stubbed.size(), stubbed.toString());
  }

  @Test
  @SuppressWarnings("unchecked")
  void metaOnWithNoNullStubsIsAnEmptyStubbedObject() {
    // Every field served ⇒ ?meta=stubs still opts in, with an empty stubbed set (served-when-wired
    // captured correctly: a field shows stubbed only where it is actually null).
    String body = Json.obj().str("poolId", "pool1abc").num("liveStake", 1000L).build();
    String annotated = ScanStubs.withMeta(true, ScanStubs.POOL, body);
    Map<String, Object> root = (Map<String, Object>) JsonParser.parse(annotated);
    Map<String, Object> meta = (Map<String, Object>) root.get("_meta");
    Map<String, Object> stubbed = (Map<String, Object>) meta.get("stubbed");
    assertTrue(stubbed.isEmpty(), stubbed.toString());
  }

  @Test
  @SuppressWarnings("unchecked")
  void metaOnHandlesAnEmptyObjectWithoutALeadingComma() {
    String annotated = ScanStubs.withMeta(true, ScanStubs.POOL, "{}");
    assertEquals("{\"_meta\":{\"stubbed\":{}}}", annotated);
    Map<String, Object> root = (Map<String, Object>) JsonParser.parse(annotated);
    assertTrue(((Map<String, Object>) root.get("_meta")).containsKey("stubbed"));
  }

  @Test
  void metaOnLeavesArraysAndNonObjectsUntouched() {
    assertSame("[1,2,3]", ScanStubs.withMeta(true, ScanStubs.POOL, "[1,2,3]"));
    assertSame(null, ScanStubs.withMeta(true, ScanStubs.POOL, null));
  }
}
