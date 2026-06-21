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
package com.zw3rk.bean.index.cnt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.anchor.BlobStore;
import com.zw3rk.bean.index.anchor.MetadataArchive;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link Cip26Archive}: snapshots an off-chain CIP-26 token-registry entry — content-addressed by
 * its self-hash, with the parsed ticker/name surfaced — into a {@code metadata_anchor} row. The
 * content address is deterministic, so the same entry archives idempotently.
 */
final class Cip26ArchiveTest {

  private static Cip26Entry bean() {
    return new Cip26Entry(
        "0a0b0cassetname", "BEAN Token", "BEAN", 6, "https://bean.example", "The BEAN token", null);
  }

  @Test
  void archivesEntryContentAddressedWithLabels() {
    Map<String, byte[]> stored = new HashMap<>();
    BlobStore store = stored::put;
    Cip26Entry e = bean();

    MetadataArchive.ArchiveRow row = Cip26Archive.archive(e, "mainnet", store, 1234L);

    assertEquals("cip26", row.anchorKind());
    assertEquals("0a0b0cassetname", row.subjectId());
    assertEquals("BEAN", row.ticker(), "the registry ticker is surfaced");
    assertEquals("BEAN Token", row.name(), "the registry name is surfaced");
    assertEquals("OK", row.hashVerified(), "OK = archived (no on-chain hash to verify against)");
    String key =
        "raw/mainnet/meta/"
            + HexFormat.of().formatHex(Blake2b.hash256(Cip26Archive.canonicalBytes(e)));
    assertEquals(key, row.r2ObjectKey(), "stored content-addressed by the entry's self-hash");
    assertNotNull(stored.get(key), "the entry blob is archived");
  }

  @Test
  void contentAddressIsDeterministic() {
    String k1 =
        Cip26Archive.archive(bean(), "mainnet", new HashMap<String, byte[]>()::put, 1L)
            .r2ObjectKey();
    String k2 =
        Cip26Archive.archive(bean(), "mainnet", new HashMap<String, byte[]>()::put, 999L)
            .r2ObjectKey();
    assertEquals(k1, k2, "same entry → same content address (idempotent archive)");
  }
}
