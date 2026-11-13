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
package com.zw3rk.bean.node.genesis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * X17 (b), node side: {@code ShelleyGenesisInjection} reads the {@code {"file": [...], "hash":
 * "..."}} form of {@code extraConfig.initialFunds} from beneath the genesis directory, as {@code
 * LedgerAccountingGenesisSeed} does. A file that is missing, whose Blake2b-256 differs from the
 * stated hash, or whose path leaves the directory is refused; with no directory the form is refused
 * as before.
 */
final class Regression_x17_file_initial_funds_form {

  private static final String ADDRESS =
      "0066878003c80c68e610236f87f742f06c53f30e4b051720faeff49f855e81366cb6f3c0d14837614afcea669d"
          + "51b8be9519eaec4a237504f8";

  private static String genesis(String fileJson, String hash) {
    return "{\"initialFunds\": {}, \"extraConfig\": {\"initialFunds\": {\"file\": "
        + fileJson
        + ", \"hash\": \""
        + hash
        + "\"}}}";
  }

  private static String hashOf(byte[] content) {
    return HexFormat.of().formatHex(Blake2b.hash256(content));
  }

  private static byte[] writeFunds(Path dir, String name) throws IOException {
    byte[] content = ("{\"" + ADDRESS + "\": 42}").getBytes(StandardCharsets.UTF_8);
    Files.write(dir.resolve(name), content);
    return content;
  }

  @Test
  void theFileFormLoadsFromBesideTheGenesis(@TempDir Path dir) throws IOException {
    byte[] content = writeFunds(dir, "funds.json");

    ShelleyGenesisInjection parsed =
        ShelleyGenesisInjection.parse(genesis("[\"funds.json\"]", hashOf(content)), dir);

    assertEquals(Map.of(ADDRESS, 42L), parsed.initialFunds());
  }

  @Test
  void aHashMismatchIsRefused(@TempDir Path dir) throws IOException {
    writeFunds(dir, "funds.json");
    String wrong = hashOf("something else".getBytes(StandardCharsets.UTF_8));

    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> ShelleyGenesisInjection.parse(genesis("[\"funds.json\"]", wrong), dir));
    assertTrue(e.getMessage().contains("hash mismatch"), e.getMessage());
  }

  @Test
  void aMissingFileIsRefused(@TempDir Path dir) {
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                ShelleyGenesisInjection.parse(
                    genesis("[\"absent.json\"]", hashOf(new byte[0])), dir));
    assertTrue(e.getMessage().contains("cannot read"), e.getMessage());
  }

  @Test
  void aPathLeavingTheDirectoryIsRefused(@TempDir Path dir) throws IOException {
    byte[] content = writeFunds(dir, "funds.json");
    String hash = hashOf(content);

    for (String escape :
        new String[] {"[\"..\", \"funds.json\"]", "[\"sub/../funds.json\"]", "[\"/etc/passwd\"]"}) {
      IllegalArgumentException e =
          assertThrows(
              IllegalArgumentException.class,
              () -> ShelleyGenesisInjection.parse(genesis(escape, hash), dir),
              escape);
      assertTrue(e.getMessage().contains("unusable path segment"), escape + ": " + e.getMessage());
    }
  }

  @Test
  void withoutADirectoryTheFormIsStillRefused(@TempDir Path dir) throws IOException {
    byte[] content = writeFunds(dir, "funds.json");

    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> ShelleyGenesisInjection.parse(genesis("[\"funds.json\"]", hashOf(content))));
    assertTrue(e.getMessage().contains("\"file\""), e.getMessage());
  }

  @Test
  void aPopulatedLegacyBlockStillWinsOverTheFile(@TempDir Path dir) throws IOException {
    byte[] content = writeFunds(dir, "funds.json");
    String legacy =
        "{\"initialFunds\": {\""
            + ADDRESS
            + "\": 7}, \"extraConfig\": {\"initialFunds\": {\"file\": [\"funds.json\"],"
            + " \"hash\": \""
            + hashOf(content)
            + "\"}}}";

    assertEquals(
        Map.of(ADDRESS, 7L), ShelleyGenesisInjection.parse(legacy, dir).initialFunds());
  }
}
