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
package com.zw3rk.bean.node.mithril.history;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.InputStream;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link DigestList} parses the certified digest list's real shape (a subset of the mainnet {@code
 * e659-i9233} list, saved 2026-10-04) and fails closed on anything unexpected.
 */
final class DigestListTest {

  private static byte[] resource(String name) throws Exception {
    try (InputStream in =
        DigestListTest.class.getResourceAsStream("/mithril/history/byron/" + name)) {
      return in.readAllBytes();
    }
  }

  @Test
  void parsesTheRealDigestListShape() throws Exception {
    Map<String, String> digests = DigestList.parse(resource("digests-00000-00001.json"));
    assertEquals(6, digests.size());
    assertEquals(
        "2cfbfd294b148ab09058adb26341e7204422bbdd07844aedf23147eee34e13b1",
        digests.get("00000.chunk"));
    assertEquals(
        "8590260700bb2e6bb252b13c6fbba5d9bf9d0a54baf9c91cd69d09a51f9193d3",
        digests.get("00001.secondary"));
  }

  @Test
  void verifyAcceptsAMatchingDigest() throws Exception {
    Map<String, String> digests = DigestList.parse(resource("digests-00000-00001.json"));
    // Case-insensitive on the actual side (a freshly-hashed digest may come back either case).
    DigestList.verify(
        digests, "00000.chunk", "2CFBFD294B148AB09058ADB26341E7204422BBDD07844AEDF23147EEE34E13B1");
  }

  @Test
  void verifyRejectsAMismatchedDigest() throws Exception {
    Map<String, String> digests = DigestList.parse(resource("digests-00000-00001.json"));
    assertThrows(
        IllegalStateException.class,
        () -> DigestList.verify(digests, "00000.chunk", "00".repeat(32)));
  }

  @Test
  void verifyRejectsAFileMissingFromTheCertifiedList() throws Exception {
    Map<String, String> digests = DigestList.parse(resource("digests-00000-00001.json"));
    assertThrows(
        IllegalStateException.class,
        () -> DigestList.verify(digests, "09233.chunk", "00".repeat(32)));
  }

  @Test
  void parseRejectsANonArrayTopLevel() {
    assertThrows(
        IllegalArgumentException.class,
        () -> DigestList.parse("{}".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
  }
}
