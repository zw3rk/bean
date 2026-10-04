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

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * THE MW5 real-data acceptance gate (plan §5 MW5 "CDB root == published for beacon (659, 9233) from
 * the saved digest list"; H2). Loads the committed {@link MithrilTestVectors#cdb9233()} vector —
 * the real mainnet {@code cardano-database} digest list for beacon {@code (epoch 659,
 * immutable_file_number 9233)}, 27,702 {@code (number, path)}-ordered {@code
 * lowercase_hex(SHA-256(file))} entries, three per sealed immutable file ({@code .chunk < .primary
 * < .secondary}) — into a fresh {@link FileImmutableDigestCache} via {@link
 * ImmutableDigestCache#append} exactly as {@link IncrementalTrioDigester} would (one {@link
 * ImmutableDigestCache.Trio} per file number, in order), then asserts {@link
 * ImmutableDigestCache#merkleRoot} for file 9233 reproduces the real aggregator's certified {@code
 * cardano_database_merkle_root} the vector carries.
 *
 * <p>This proves the cache's wire format, append sequencing, and {@link MithrilMmr} wiring against
 * real chain data end-to-end — the complement to {@link FileImmutableDigestCacheTest}'s synthetic
 * unit coverage. It does not itself exercise {@link IncrementalTrioDigester}'s block
 * <i>reconstruction</i> (building a trio from bean's own block bytes rather than an already-known
 * digest list) — see {@link IncrementalTrioDigesterMainnetRealDataTest} for that real-data gate
 * (added in the supervisor rework round, 2026-10-04; real block bytes are available for it, fetched
 * from the public Mithril CDN, but kept scratchpad-only since the ~36 MB of real {@code .chunk}
 * bytes it needs are not vendored into the repo — see that class's own javadoc).
 *
 * <p>Unlike the original round of this test (which read the saved aggregator responses directly
 * from a per-machine scratchpad path and skipped via {@code assumeTrue} when absent, per {@code
 * CLAUDE-AGENT-RULES.md} / the plan's "real-data evidence (read-only)"), this gate now reads the
 * vectors MW6 committed to {@code src/test/resources/mithril/vectors/} ({@code 2843abe19}), so it
 * runs unconditionally — on every machine and in CI, not only on the box that fetched the data.
 */
final class FileImmutableDigestCacheMainnetRealDataTest {

  private static final int MAGIC = 764824073; // mainnet

  @Test
  void cdbRootFromTheSavedMainnetDigestListMatchesTheCertifiedRootForBeacon659_9233(
      @TempDir Path dir) throws IOException {
    MithrilTestVectors.CdbVector v = MithrilTestVectors.cdb9233();
    assertEquals(659L, v.epoch());
    assertEquals(9233L, v.immutableFileNumber());
    List<String> digests = v.digestsInOrder();
    assertEquals(
        (v.immutableFileNumber() + 1) * 3,
        digests.size(),
        "expected 3 digests per file for a contiguous run of files [0, "
            + v.immutableFileNumber()
            + "]");

    try (FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir, MAGIC)) {
      HexFormat hex = HexFormat.of();
      // appendAll (round-2 review, Low): one force/header-rewrite/checkpoint-write for the whole
      // 9,234-trio seed instead of one per trio — this gate's own durability needs nothing stronger
      // than "the whole seed is there or the test fails" (see FileImmutableDigestCache#appendAll's
      // javadoc for why this bulk path is test/seed-only, never for the live signer path).
      List<ImmutableDigestCache.Trio> trios = new ArrayList<>();
      for (long fileNo = 0; fileNo <= v.immutableFileNumber(); fileNo++) {
        int base = (int) (fileNo * 3); // the vector is already (number, path) ordered — see javadoc
        trios.add(
            new ImmutableDigestCache.Trio(
                hex.parseHex(digests.get(base)),
                hex.parseHex(digests.get(base + 1)),
                hex.parseHex(digests.get(base + 2))));
      }
      cache.appendAll(trios);
      assertEquals(v.immutableFileNumber() + 1, cache.contiguousFrom0());

      byte[] root = cache.merkleRoot(v.immutableFileNumber());
      assertEquals(
          v.expectedMerkleRootHex(),
          hex.formatHex(root),
          "CDB root must equal the certified root for (659, " + v.immutableFileNumber() + ")");
    }
  }
}
