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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/**
 * {@link CardanoDatabaseDigests} — leaf ordering + the live cardano-database Merkle-root recompute.
 * The MMR itself is locked by {@link MithrilMmrTest}; here we pin the leaf <i>ordering</i>
 * (upstream {@code ImmutableFile} order: by number, then {@code .chunk < .primary < .secondary})
 * and, when a real digests file is supplied, the full pipeline against a certificate's signed root.
 */
final class CardanoDatabaseDigestsTest {

  private static List<String> orderedDigests(String json) {
    List<byte[]> leaves =
        CardanoDatabaseDigests.orderedLeaves(json.getBytes(StandardCharsets.UTF_8));
    List<String> out = new ArrayList<>(leaves.size());
    for (byte[] b : leaves) {
      out.add(new String(b, StandardCharsets.US_ASCII));
    }
    return out;
  }

  @Test
  void ordersByNumberThenChunkPrimarySecondary() {
    // Scrambled input across two immutable numbers and all three file types.
    String json =
        "["
            + "{\"immutable_file_name\":\"00001.primary\",\"digest\":\"aa\"},"
            + "{\"immutable_file_name\":\"00000.chunk\",\"digest\":\"bb\"},"
            + "{\"immutable_file_name\":\"00000.secondary\",\"digest\":\"cc\"},"
            + "{\"immutable_file_name\":\"00000.primary\",\"digest\":\"dd\"},"
            + "{\"immutable_file_name\":\"00001.chunk\",\"digest\":\"ee\"}"
            + "]";
    // chunk < primary < secondary within a number; numbers ascending.
    assertEquals(List.of("bb", "dd", "cc", "ee", "aa"), orderedDigests(json));
  }

  @Test
  void ordersByNumericNumberNotZeroPaddedString() {
    // Past 99999, a naive string sort would put "100000" before "99999"; the numeric sort must not.
    String json =
        "["
            + "{\"immutable_file_name\":\"100000.chunk\",\"digest\":\"big\"},"
            + "{\"immutable_file_name\":\"99999.chunk\",\"digest\":\"small\"}"
            + "]";
    assertEquals(List.of("small", "big"), orderedDigests(json));
  }

  /**
   * Live: recompute the MMR root from a REAL cardano-database digests file and assert it equals the
   * certificate's signed {@code cardano_database_merkle_root}. Opt-in (the digests file is
   * multi-MB, unsuitable to vendor): {@code -Dbean.mithril.digests=<file>
   * -Dbean.mithril.cert.root=<hex>}.
   */
  @Test
  @EnabledIfSystemProperty(named = "bean.mithril.digests", matches = ".+")
  void liveDigestsRootMatchesCertificate() throws Exception {
    Path digests = Path.of(System.getProperty("bean.mithril.digests"));
    String expectedRoot = System.getProperty("bean.mithril.cert.root");
    assertEquals(expectedRoot, CardanoDatabaseDigests.rootHex(Files.readAllBytes(digests)));
  }

  // AD53 (+): a 6-digit immutable number counts for the beacon binding; (-) non-digit or short
  // names are still skipped; regression: a list past 99999 binds at its true maximum.
  @Test
  void ad53MaxImmutableNumberCountsSixDigitNames() {
    String json =
        "["
            + "{\"immutable_file_name\":\"99999.chunk\",\"digest\":\"aa\"},"
            + "{\"immutable_file_name\":\"100000.chunk\",\"digest\":\"bb\"},"
            + "{\"immutable_file_name\":\"100001.primary\",\"digest\":\"cc\"}"
            + "]";
    assertEquals(
        100001L,
        CardanoDatabaseDigests.parseDigests(json.getBytes(StandardCharsets.UTF_8))
            .maxImmutableNumber()
            .getAsLong());
    String five =
        "[{\"immutable_file_name\":\"00012.chunk\",\"digest\":\"aa\"}]";
    assertEquals(
        12L,
        CardanoDatabaseDigests.parseDigests(five.getBytes(StandardCharsets.UTF_8))
            .maxImmutableNumber()
            .getAsLong());
  }
}
