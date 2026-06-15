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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * {@link AncillaryManifest} parsing + {@code computeHash} — the message the Mithril ancillary
 * Ed25519 key signs. Anchored to the upstream {@code AncillaryFilesManifest::compute_hash} test
 * vectors (mithril {@code
 * internal/cardano-node/mithril-cardano-node-internal-database/.../ancillary_files_manifest.rs}):
 * SHA-256 over each {@code data} entry's {@code path.bytes ‖ sha256hex.bytes}, iterated in Rust
 * {@code BTreeMap<PathBuf>} (component-wise) order.
 */
final class AncillaryManifestTest {

  private static final HexFormat HEX = HexFormat.of();

  @Test
  void computeHashMatchesUpstreamVector() {
    // Verbatim from mithril's compute_hash() unit test: data {file1->hash1, file2->hash2}.
    AncillaryManifest m =
        AncillaryManifest.of(
            new String[][] {{"file1", "hash1"}, {"file2", "hash2"}}, /* signature */ null);
    assertEquals(
        "7b9692db6c1775d208037ed3445da9c8b173a9db5702ee34d125d6cf15bcf67f",
        HEX.formatHex(m.computeHash()),
        "compute_hash must match the upstream AncillaryFilesManifest vector");
  }

  @Test
  void computeHashIsOrderIndependentByPath() {
    // Upstream asserts BTreeMap order, not insertion order — reversed input yields the same hash.
    AncillaryManifest reversed =
        AncillaryManifest.of(new String[][] {{"file2", "hash2"}, {"file1", "hash1"}}, null);
    assertEquals(
        "7b9692db6c1775d208037ed3445da9c8b173a9db5702ee34d125d6cf15bcf67f",
        HEX.formatHex(reversed.computeHash()));
  }

  @Test
  void computeHashOfEmptyDataIsSha256OfEmpty() {
    AncillaryManifest empty = AncillaryManifest.of(new String[][] {}, null);
    assertEquals(
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
        HEX.formatHex(empty.computeHash()),
        "empty manifest hashes to SHA-256 of the empty string");
  }

  @Test
  void pathBufComponentOrderingNotPlainStringOrdering() {
    // Rust Path Ord compares COMPONENTS: "a/b" -> [a,b] sorts BEFORE "a-b" -> [a-b] (a < a-b),
    // whereas plain string order puts "a-b" first ('-' 0x2D < '/' 0x2F). The manifest hash depends
    // on the component ordering, so a string-sort would silently diverge here.
    AncillaryManifest a = AncillaryManifest.of(new String[][] {{"a/b", "h1"}, {"a-b", "h2"}}, null);
    AncillaryManifest b = AncillaryManifest.of(new String[][] {{"a-b", "h2"}, {"a/b", "h1"}}, null);
    assertArrayEquals(
        a.computeHash(), b.computeHash(), "ordering must be canonical, not input order");
    // The canonical order is [a/b, a-b]; assert the first-iterated entry is "a/b".
    assertEquals("a/b", a.sortedEntries().get(0).path());
  }

  @Test
  void parsesManifestJson() {
    String json =
        "{\"data\":{\"ledger/42/state\":\"aa\",\"ledger/42/tables\":\"bb\"},"
            + "\"signature\":\""
            + "ab".repeat(64) // 64-byte plain-hex Ed25519 signature
            + "\"}";
    AncillaryManifest m = AncillaryManifest.parse(json.getBytes(StandardCharsets.UTF_8));
    assertEquals(2, m.sortedEntries().size());
    assertEquals("ledger/42/state", m.sortedEntries().get(0).path());
    assertEquals("aa", m.sortedEntries().get(0).sha256Hex());
    assertEquals(64, m.signature().length, "signature decodes to 64 raw bytes");
  }

  @Test
  void parsesJsonHexEncodedSignature() {
    // The other ProtocolKey codec: hex of a JSON byte array. mithril's decode_key tries one then
    // the other; bean must accept both. A 64-int JSON array, hex-encoded, must decode to 64 bytes.
    StringBuilder arr = new StringBuilder("[");
    for (int i = 0; i < 64; i++) arr.append(i == 0 ? "" : ",").append(i);
    arr.append("]");
    String jsonHexSig = HEX.formatHex(arr.toString().getBytes(StandardCharsets.US_ASCII));
    String json = "{\"data\":{},\"signature\":\"" + jsonHexSig + "\"}";
    AncillaryManifest m = AncillaryManifest.parse(json.getBytes(StandardCharsets.UTF_8));
    byte[] expected = new byte[64];
    for (int i = 0; i < 64; i++) expected[i] = (byte) i;
    assertArrayEquals(expected, m.signature());
  }

  @Test
  void rejectsManifestWithoutSignature() {
    String json = "{\"data\":{\"x\":\"yy\"}}";
    assertThrows(
        IllegalArgumentException.class,
        () -> AncillaryManifest.parse(json.getBytes(StandardCharsets.UTF_8)));
  }
}
