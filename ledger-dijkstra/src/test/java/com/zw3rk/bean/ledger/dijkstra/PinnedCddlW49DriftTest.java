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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * The W49 leios-main pin: {@code dijkstra.cddl} and the golden {@code tx.cbor} at cardano-ledger
 * {@code cf400247}, vendored beside the W42 files. The same drift discipline as {@code
 * PinnedCddlW41DriftTest}: a stale vendored artifact fails closed here, not silently on the wire.
 * The W49 CDDL carries {@code bls_key = [bls_pubkey : bytes .size 192, bls_possession_proof : bytes
 * .size 96]} (cardano-ledger #6290) and resolves the type-level proof of possession (#6226).
 */
final class PinnedCddlW49DriftTest {

  @Test
  void w49CddlHasNotDrifted() throws Exception {
    String content =
        Files.readString(
            Path.of("src/test/resources/golden/dijkstra-w49.cddl"), StandardCharsets.UTF_8);
    assertEquals(PinnedCddl.W49_CDDL_SHA256, sha256Hex(content.getBytes(StandardCharsets.UTF_8)));
    // The file's own size guards against a silent truncation or append the hash would also catch.
    assertEquals(954, content.split("\n", -1).length - 1);
    // The uncompressed BLS key line is present exactly once.
    long blsLines = content.lines().filter(line -> line.contains("bls_key = [bls_pubkey")).count();
    assertEquals(1, blsLines);
  }

  @Test
  void w49GoldenTxHasNotDrifted() throws Exception {
    byte[] golden = Files.readAllBytes(Path.of("src/test/resources/golden/dijkstra-tx-w49.cbor"));
    assertEquals(PinnedCddl.W49_GOLDEN_TX_SHA256, sha256Hex(golden));
    assertEquals(15666, golden.length);
  }

  private static String sha256Hex(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }
}
