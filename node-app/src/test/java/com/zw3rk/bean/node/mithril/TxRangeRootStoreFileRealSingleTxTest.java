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

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Plan §8 item 1 real-data gate through the CANONICAL store: the real mainnet single-tx range
 * {@code [3300, 3315)} (mainnet blocks 0-3299 are empty, so 220 {@code appendEmpty} calls precede
 * it) is appended to a real {@link TxRangeRootStoreFile} as its 64-byte raw sub-root, and the
 * resulting sole peak must equal the live certificate's master leaf. Vector provenance: see the
 * vector file's {@code _provenance} (read-only here).
 */
final class TxRangeRootStoreFileRealSingleTxTest {

  private static final int MAINNET = 764824073;

  @SuppressWarnings("unchecked")
  private static Map<String, Object> vector() {
    try (var in =
        TxRangeRootStoreFileRealSingleTxTest.class.getResourceAsStream(
            "/mithril/vectors/ctx-range-single-leaf-3300-3315.json")) {
      if (in == null) {
        throw new IOException("missing test vector resource");
      }
      return (Map<String, Object>)
          DiagnosticsJson.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static void assertState(TxRangeRootStoreFile store, byte[] leaf) {
    assertEquals(3315L, store.settledEnd());
    assertEquals(1, store.peaks().size());
    assertArrayEquals(leaf, store.peaks().get(0).root());
    assertArrayEquals(leaf, store.rootWithTail(List.of()));
  }

  @Test
  void realSingleTxRangeThroughTheStoreYieldsTheCertificateMasterLeaf(@TempDir Path dir)
      throws IOException {
    Map<String, Object> v = vector();
    byte[] subRoot = HexFormat.of().parseHex((String) v.get("expected_sub_root_hex"));
    byte[] leaf = HexFormat.of().parseHex((String) v.get("expected_master_leaf_hex"));
    assertEquals(64, subRoot.length);

    Path mithril = dir.resolve("mithril");
    TxRangeRootStoreFile store = TxRangeRootStoreFile.open(mithril, MAINNET);
    try {
      for (long s = 0; s < 3300; s += TxRangeRootStore.BLOCK_RANGE_LENGTH) {
        store.appendEmpty(s);
      }
      store.append(3300, subRoot);
      assertState(store, leaf);
    } finally {
      store.close();
    }

    TxRangeRootStoreFile reopened = TxRangeRootStoreFile.open(mithril, MAINNET);
    try {
      assertState(reopened, leaf);
    } finally {
      reopened.close();
    }
  }
}
