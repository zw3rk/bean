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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** {@link MithrilHistoryBackfillMain#parseArgs} — the CLI's own argument contract. */
final class MithrilHistoryBackfillMainTest {

  @Test
  void parsesAFullSetOfArgumentsWithDefaults() {
    MithrilHistoryBackfillMain.Args a =
        MithrilHistoryBackfillMain.parseArgs(
            new String[] {
              "--to-chunk", "207",
              "--work-dir", "/tmp/mw4-work",
              "--digests-file", "/tmp/digests.json"
            });
    assertEquals("mainnet", a.network());
    assertEquals(0, a.fromChunk());
    assertEquals(207, a.toChunk());
    assertEquals(Path.of("/tmp/mw4-work"), a.workDir());
    assertEquals(Path.of("/tmp/digests.json"), a.digestsFile());
    assertNull(a.digestsUrl());
    assertNull(a.cdnTemplate());
    assertNull(a.genesisHashHex());
  }

  @Test
  void parsesEveryExplicitOverride() {
    MithrilHistoryBackfillMain.Args a =
        MithrilHistoryBackfillMain.parseArgs(
            new String[] {
              "--network", "preprod",
              "--from-chunk", "10",
              "--to-chunk", "20",
              "--work-dir", "/tmp/w",
              "--digests-url", "https://example/digests",
              "--cdn-template", "https://example/{immutable_file_number}.tar.zst",
              "--genesis-hash", "aa".repeat(32)
            });
    assertEquals("preprod", a.network());
    assertEquals(10, a.fromChunk());
    assertEquals(20, a.toChunk());
    assertEquals("https://example/digests", a.digestsUrl());
    assertEquals("https://example/{immutable_file_number}.tar.zst", a.cdnTemplate());
    assertEquals("aa".repeat(32), a.genesisHashHex());
  }

  @Test
  void rejectsAMissingToChunk() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            MithrilHistoryBackfillMain.parseArgs(
                new String[] {"--work-dir", "/tmp/w", "--digests-file", "/tmp/d"}));
  }

  @Test
  void rejectsAMissingWorkDir() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            MithrilHistoryBackfillMain.parseArgs(
                new String[] {"--to-chunk", "1", "--digests-file", "/tmp/d"}));
  }

  @Test
  void rejectsWhenNeitherDigestsFlagIsGiven() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            MithrilHistoryBackfillMain.parseArgs(
                new String[] {"--to-chunk", "1", "--work-dir", "/tmp/w"}));
  }

  @Test
  void rejectsAnUnknownArgument() {
    assertThrows(
        IllegalArgumentException.class,
        () -> MithrilHistoryBackfillMain.parseArgs(new String[] {"--bogus", "x"}));
  }

  @Test
  void aTrailingFlagWithoutAValueIsAnIllegalArgumentNotAnArrayIndexError() {
    for (String flag :
        new String[] {
          "--network",
          "--from-chunk",
          "--to-chunk",
          "--work-dir",
          "--digests-file",
          "--digests-url",
          "--cdn-template",
          "--genesis-hash"
        }) {
      IllegalArgumentException e =
          assertThrows(
              IllegalArgumentException.class,
              () -> MithrilHistoryBackfillMain.parseArgs(new String[] {flag}),
              flag);
      assertEquals(flag + " requires a value", e.getMessage());
    }
  }
}
