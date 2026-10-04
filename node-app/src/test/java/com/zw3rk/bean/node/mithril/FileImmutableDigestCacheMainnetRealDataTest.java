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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * THE MW5 real-data acceptance gate (plan §5 MW5 "CDB root == published for beacon (659, 9233) from
 * the saved digest list"; H2). Loads the real mainnet digest list fetched read-only 2026-10-04 (the
 * 27,702 {@code {immutable_file_name, digest}} entries for files {@code [00000,09233]}, {@code
 * scratchpad/grok/data/mithril/mainnet-cdb-digests-latest.json}) into a fresh {@link
 * FileImmutableDigestCache} via {@link ImmutableDigestCache#append} exactly as {@link
 * IncrementalTrioDigester} would (one {@link ImmutableDigestCache.Trio} per file number, in order),
 * then asserts {@link ImmutableDigestCache#merkleRoot} for file 9233 reproduces the real
 * aggregator's certified {@code cardano_database_merkle_root} for beacon {@code (epoch 659,
 * immutable_file_number 9233)} ({@code scratchpad/grok/data/mithril/mainnet-cert-cdb-9233.json}).
 *
 * <p>This proves the cache's wire format, append sequencing, and {@link MithrilMmr} wiring against
 * real chain data end-to-end — the complement to {@link FileImmutableDigestCacheTest}'s synthetic
 * unit coverage. It does not exercise {@link IncrementalTrioDigester}'s block reconstruction (no
 * real mainnet block bytes are available in this environment — see that class's test for the
 * synthetic/real-preview-fixture coverage it does have).
 *
 * <p>Per {@code CLAUDE-AGENT-RULES.md} / the plan's "real-data evidence (read-only)": reads the
 * saved aggregator responses directly from the scratchpad copy rather than vendoring them into the
 * repo (MW6 owns turning these into committed {@code src/test/resources/mithril/vectors/*} fixtures
 * — plan §5 MW6); until that lands, this test skips (does not fail) when the scratchpad path is
 * unavailable, exactly as the H1 gate test for MW2's CSD root does for its own saved fixture.
 */
final class FileImmutableDigestCacheMainnetRealDataTest {

  private static final Path DIGESTS_JSON =
      Path.of(
          "/private/tmp/claude-501/-Users-angerman-Projects-iohk-cardano-bean"
              + "/5a269f82-f076-47d7-b2e0-64e2ec9c5f3e/scratchpad/grok/data/mithril"
              + "/mainnet-cdb-digests-latest.json");
  private static final Path CERT_JSON =
      Path.of(
          "/private/tmp/claude-501/-Users-angerman-Projects-iohk-cardano-bean"
              + "/5a269f82-f076-47d7-b2e0-64e2ec9c5f3e/scratchpad/grok/data/mithril"
              + "/mainnet-cert-cdb-9233.json");
  private static final long BEACON_IMMUTABLE_FILE_NUMBER = 9233;
  private static final int MAGIC = 764824073; // mainnet

  @Test
  void cdbRootFromTheSavedMainnetDigestListMatchesTheCertifiedRootForBeacon659_9233(
      @TempDir Path dir) throws IOException {
    assumeTrue(
        Files.exists(DIGESTS_JSON) && Files.exists(CERT_JSON),
        "scratchpad real-data fixtures not present on this machine — see class javadoc");

    List<CardanoDatabaseDigests.Entry> entries =
        CardanoDatabaseDigests.parse(Files.readAllBytes(DIGESTS_JSON));
    // Group the flat entry list into one Trio per immutable-file number — exactly the shape
    // IncrementalTrioDigester hands to ImmutableDigestCache#append, just sourced from the saved
    // digest list instead of a live reconstruction.
    Map<Long, byte[][]> byNumber = new TreeMap<>(); // [chunk, primary, secondary]
    for (CardanoDatabaseDigests.Entry e : entries) {
      byte[][] slot = byNumber.computeIfAbsent(e.number(), k -> new byte[3][]);
      int idx = kindIndex(e.fileName());
      slot[idx] = HexFormat.of().parseHex(e.digestHex());
    }
    assertEquals(
        BEACON_IMMUTABLE_FILE_NUMBER + 1,
        byNumber.size(),
        "expected a contiguous run of files [0, " + BEACON_IMMUTABLE_FILE_NUMBER + "]");

    try (FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir, MAGIC)) {
      for (Map.Entry<Long, byte[][]> e : byNumber.entrySet()) {
        byte[][] slot = e.getValue();
        cache.append(e.getKey(), new ImmutableDigestCache.Trio(slot[0], slot[1], slot[2]));
      }
      assertEquals(BEACON_IMMUTABLE_FILE_NUMBER + 1, cache.contiguousFrom0());

      byte[] root = cache.merkleRoot(BEACON_IMMUTABLE_FILE_NUMBER);
      String rootHex = HexFormat.of().formatHex(root);

      String certifiedRoot = certifiedMerkleRoot();
      assertEquals(
          certifiedRoot, rootHex, "CDB root must equal the certified root for (659, 9233)");
    }
  }

  private static int kindIndex(String fileName) {
    if (fileName.endsWith(".chunk")) {
      return 0;
    }
    if (fileName.endsWith(".primary")) {
      return 1;
    }
    if (fileName.endsWith(".secondary")) {
      return 2;
    }
    throw new IllegalArgumentException("unrecognised immutable file name: " + fileName);
  }

  @SuppressWarnings("unchecked")
  private static String certifiedMerkleRoot() throws IOException {
    String json = Files.readString(CERT_JSON, StandardCharsets.UTF_8);
    Map<String, Object> cert = (Map<String, Object>) DiagnosticsJson.parse(json);
    Map<String, Object> protocolMessage = (Map<String, Object>) cert.get("protocol_message");
    Map<String, Object> parts = (Map<String, Object>) protocolMessage.get("message_parts");
    return (String) parts.get("cardano_database_merkle_root");
  }
}
