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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * LF4b (1) and (3). (1) Owner ruling 2026-10-14 "Warn, keep running": a dijkstra-genesis key bean
 * does not know is ignored, as every Haskell revision does (pin {@code PParams.hs:361-379}, relays
 * {@code :261-267}, w41 {@code 505fa722 :442-468}: the {@code FromJSON} reads named keys with
 * {@code .:} and never rejects an extra one), and ONE warning at boot names it. (3)
 * perasMinCandidateBlockAge is a {@code SlotInterval}, a {@code Word32} (cardano-base {@code
 * Slot.hs:56-61}), so it is bounded to [0, 2^32-1].
 */
final class DijkstraGenesisLf4bTest {

  private static String w41() throws IOException {
    try (InputStream in =
        DijkstraGenesisLf4bTest.class.getResourceAsStream(
            "/genesis/synthetic-dijkstra-genesis-w41.json")) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  /** The WARNING lines the node's logger (BeanLoggerFinder: WARNING goes to stderr) wrote. */
  private static List<String> warningsFromReading(String json, Path dir) throws IOException {
    Path shelley = dir.resolve("shelley-genesis.json");
    Files.writeString(dir.resolve("dijkstra-genesis.json"), json);
    PrintStream oldErr = System.err;
    ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
    System.setErr(new PrintStream(errBuf, true, StandardCharsets.UTF_8));
    try {
      DijkstraGenesis.readSibling(shelley).orElseThrow();
    } finally {
      System.setErr(oldErr);
    }
    return errBuf
        .toString(StandardCharsets.UTF_8)
        .lines()
        .filter(l -> l.contains("dijkstra-genesis.json"))
        .toList();
  }

  /** (-) Unknown keys: exactly one warning, naming every unknown key; the file still loads. */
  @Test
  void unknownKeysAreWarnedAboutOnce(@TempDir Path dir) throws IOException {
    String json = w41().replaceFirst("\\{", "{\n  \"somethingNew\": 7,\n  \"andAnother\": 1,");
    List<String> w = warningsFromReading(json, dir);
    assertEquals(1, w.size(), w.toString());
    String msg = w.get(0);
    assertTrue(msg.contains("somethingNew") && msg.contains("andAnother"), msg);
  }

  /** (+) A document of known keys only (including upstream's optional ones) logs nothing. */
  @Test
  void knownKeysAreNotWarnedAbout(@TempDir Path dir) throws IOException {
    assertEquals(List.of(), warningsFromReading(w41(), dir));
  }

  /** (-) A SlotInterval is a Word32: 2^32 is refused. */
  @Test
  void perasMinCandidateBlockAgeAboveWord32IsRefused() throws IOException {
    String json =
        w41()
            .replace(
                "\"perasMinCandidateBlockAge\": 0", "\"perasMinCandidateBlockAge\": 4294967296");
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> DijkstraGenesis.parse(json));
    assertTrue(e.getMessage().contains("perasMinCandidateBlockAge"), e.getMessage());
  }

  /** (+) 2^32-1 is the largest Word32 and is read. */
  @Test
  void perasMinCandidateBlockAgeAtWord32MaxIsRead() throws IOException {
    String json =
        w41()
            .replace(
                "\"perasMinCandidateBlockAge\": 0", "\"perasMinCandidateBlockAge\": 4294967295");
    assertEquals(
        4294967295L, DijkstraGenesis.parse(json).w41().orElseThrow().perasMinCandidateBlockAge());
  }
}
