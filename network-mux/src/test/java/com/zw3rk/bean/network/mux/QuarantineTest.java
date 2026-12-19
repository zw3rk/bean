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
package com.zw3rk.bean.network.mux;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * OWNER 2026-12-18: the raw bytes of a peer message that broke a mini-protocol are kept on disk for
 * analysis, bounded (darwin-2 filled its disk in November), deduped, and written off the protocol
 * thread without ever throwing into it.
 */
final class QuarantineTest {

  @TempDir Path tmp;

  @AfterEach
  void uninstall() {
    Quarantine.install(null);
  }

  private static Quarantine.Item item(String protocol) {
    return new Quarantine.Item(
        protocol,
        "responder",
        "in 1.2.3.4:3001",
        6,
        "3",
        new IllegalStateException("bad body", new ArithmeticException("deep cause")),
        null);
  }

  private static void await(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertTrue(condition.getAsBoolean(), "condition not met within 10 s");
  }

  private static List<Path> files(Path dir, String glob) throws IOException {
    if (!Files.isDirectory(dir)) {
      return List.of();
    }
    try (Stream<Path> s = Files.list(dir)) {
      return s.filter(
              p -> p.getFileSystem().getPathMatcher("glob:" + glob).matches(p.getFileName()))
          .sorted()
          .toList();
    }
  }

  private static String sha256(byte[] b) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
  }

  /** (+) The file holds the exact bytes; the sidecar names what broke, where and how. */
  @Test
  void writesTheBytesAndASidecar() throws Exception {
    Path dir = tmp.resolve("quarantine");
    Quarantine q = Quarantine.onDisk(dir, Quarantine.Config.DEFAULTS, "abc1234");
    byte[] bytes = {(byte) 0x84, (byte) 0xa1, 0x00, 0x07};

    Quarantine.Receipt r = q.quarantine(item("tx-submission2"), bytes, 0, bytes.length);

    assertNotNull(r);
    assertEquals(sha256(bytes), r.sha256());
    assertEquals("84a10007", r.prefixHex());
    assertFalse(r.duplicate());
    await(() -> Files.exists(r.file()));
    assertArrayEquals(bytes, Files.readAllBytes(r.file()));
    String name = r.file().getFileName().toString();
    assertTrue(
        name.matches("\\d{8}T\\d{6}\\.\\d{3}Z-tx-submission2-in_1.2.3.4_3001-[0-9a-f]{12}\\.cbor"),
        name);
    assertTrue(name.endsWith(r.sha256().substring(0, 12) + ".cbor"), name);
    Path sidecar = r.file().resolveSibling(name.replace(".cbor", ".json"));
    await(() -> Files.exists(sidecar));
    String json = Files.readString(sidecar);
    for (String field :
        List.of(
            "\"protocol\":\"tx-submission2\"",
            "\"direction\":\"responder\"",
            "\"peer\":\"in 1.2.3.4:3001\"",
            "\"eraArm\":6",
            "\"messageTag\":\"3\"",
            "\"exception\":\"java.lang.IllegalStateException\"",
            "\"message\":\"bad body\"",
            "java.lang.ArithmeticException: deep cause",
            "\"length\":4",
            "\"storedLength\":4",
            "\"truncated\":false",
            "\"sha256\":\"" + r.sha256() + "\"",
            "\"nodeVersion\":\"abc1234\"")) {
      assertTrue(json.contains(field), field + " in " + json);
    }
    await(() -> q.written().getOrDefault("tx-submission2", 0L) == 1L);
    assertTrue(r.describe().contains("sha256=" + r.sha256()), r.describe());
  }

  /** (+) An item over the per-item cap is cut and flagged; the hash is of the whole item. */
  @Test
  void anOversizedItemIsTruncatedAndFlagged() throws Exception {
    Path dir = tmp.resolve("q");
    Quarantine q = Quarantine.onDisk(dir, new Quarantine.Config(8, 10, 1 << 20, 16), "v");
    byte[] big = new byte[100];
    for (int i = 0; i < big.length; i++) {
      big[i] = (byte) i;
    }
    Quarantine.Receipt r = q.quarantine(item("block-fetch"), big, 0, big.length);
    await(() -> Files.exists(r.file()));
    assertEquals(8, Files.size(r.file()));
    assertEquals(sha256(big), r.sha256());
    Path sidecar =
        r.file().resolveSibling(r.file().getFileName().toString().replace(".cbor", ".json"));
    await(() -> Files.exists(sidecar));
    String json = Files.readString(sidecar);
    assertTrue(json.contains("\"length\":100"), json);
    assertTrue(json.contains("\"storedLength\":8"), json);
    assertTrue(json.contains("\"truncated\":true"), json);
  }

  /** (−) The same bytes again are counted against the first file, never written twice. */
  @Test
  void theSameBytesAreDeduped() throws Exception {
    Path dir = tmp.resolve("q");
    Quarantine q = Quarantine.onDisk(dir, Quarantine.Config.DEFAULTS, "v");
    byte[] bytes = {1, 2, 3};
    Quarantine.Receipt first = q.quarantine(item("chain-sync"), bytes, 0, 3);
    await(() -> Files.exists(first.file()));
    Quarantine.Receipt again = q.quarantine(item("chain-sync"), bytes, 0, 3);

    assertTrue(again.duplicate());
    assertEquals(first.file(), again.file());
    assertEquals(1L, q.deduped().get("chain-sync"));
    await(() -> sidecarContains(first.file(), "\"repeats\":1"));
    assertEquals(1, files(dir, "*.cbor").size());

    // A restart indexes what is there: the bytes are still a repeat.
    Quarantine restarted = Quarantine.onDisk(dir, Quarantine.Config.DEFAULTS, "v");
    assertTrue(restarted.quarantine(item("chain-sync"), bytes, 0, 3).duplicate());
    assertEquals(1, files(dir, "*.cbor").size());
  }

  private static boolean sidecarContains(Path data, String text) {
    try {
      Path s = data.resolveSibling(data.getFileName().toString().replace(".cbor", ".json"));
      return Files.exists(s) && Files.readString(s).contains(text);
    } catch (IOException e) {
      return false;
    }
  }

  /** (+) Over the file cap the oldest go first, sidecars with them. */
  @Test
  void theFileCapEvictsOldestFirst() throws Exception {
    Path dir = tmp.resolve("q");
    Quarantine q = Quarantine.onDisk(dir, new Quarantine.Config(1 << 10, 3, 1 << 20, 64), "v");
    Quarantine.Receipt last = null;
    for (int i = 0; i < 5; i++) {
      last = q.quarantine(item("keep-alive"), new byte[] {(byte) i, 9, 9}, 0, 3);
      Thread.sleep(5); // distinct millisecond names keep the order visible
    }
    Quarantine.Receipt newest = last;
    await(() -> q.written().getOrDefault("keep-alive", 0L) == 5L);
    await(() -> filesQuietly(dir, "*.cbor").size() == 3);
    assertEquals(3, files(dir, "*.json").size());
    assertTrue(Files.exists(newest.file()), "the newest stays");
  }

  /** (+) Over the byte cap the oldest go first. */
  @Test
  void theByteCapEvictsOldestFirst() throws Exception {
    Path dir = tmp.resolve("q");
    Quarantine q = Quarantine.onDisk(dir, new Quarantine.Config(1 << 10, 100, 25, 64), "v");
    for (int i = 0; i < 4; i++) {
      q.quarantine(item("peer-sharing"), new byte[] {(byte) i, 1, 2, 3, 4, 5, 6, 7, 8, 9}, 0, 10);
    }
    await(() -> q.written().getOrDefault("peer-sharing", 0L) == 4L);
    await(() -> filesQuietly(dir, "*.cbor").size() == 2);
  }

  private static List<Path> filesQuietly(Path dir, String glob) {
    try {
      return files(dir, glob);
    } catch (IOException e) {
      return List.of();
    }
  }

  /** (−) A store that cannot write never throws into the caller; the item is counted dropped. */
  @Test
  void aFailingWriteNeverThrowsAndIsCounted() throws Exception {
    Path notADir = Files.writeString(tmp.resolve("occupied"), "a file where the dir should be");
    Quarantine q = Quarantine.onDisk(notADir, Quarantine.Config.DEFAULTS, "v");
    byte[] bytes = {5, 6, 7};
    Quarantine.Receipt r =
        assertDoesNotThrow(() -> q.quarantine(item("handshake"), bytes, 0, bytes.length));
    assertNotNull(r);
    await(() -> q.dropped().getOrDefault("handshake", 0L) == 1L);
    assertEquals(0L, q.written().getOrDefault("handshake", 0L));
    // Bad arguments are swallowed too.
    assertDoesNotThrow(() -> q.quarantine(item("handshake"), bytes, 2, 10));
  }

  /** (−) Disabled until installed; once installed, carried bytes are quarantined exactly once. */
  @Test
  void disabledUntilInstalledAndCarriedBytesAreWrittenOnce() throws Exception {
    byte[] bytes = {(byte) 0x82, 0x01, 0x02};
    RuntimeException failure = Quarantine.attach(new IllegalStateException("x"), bytes, "n", 4);
    assertTrue(
        Quarantine.quarantineCarried(failure, "leios-fetch", "responder", "p").isEmpty(),
        "disabled: nothing written");

    Path dir = tmp.resolve("q");
    Quarantine.install(Quarantine.onDisk(dir, Quarantine.Config.DEFAULTS, "v"));
    RuntimeException again = Quarantine.attach(new IllegalStateException("y"), bytes, "n", 4);
    Quarantine.Receipt r =
        Quarantine.quarantineCarried(again, "leios-fetch", "responder", "p").orElseThrow();
    assertEquals(r, Quarantine.quarantineCarried(again, "leios-fetch", "responder", "p").get());
    await(() -> Files.exists(r.file()));
    assertArrayEquals(bytes, Files.readAllBytes(r.file()));
    assertNull(Quarantine.messageTagOf(new byte[] {0x01}, 0, 1));
    assertEquals("1", Quarantine.messageTagOf(bytes, 0, bytes.length));
  }
}
