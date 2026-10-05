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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.ledger.byron.ByronBlock;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * LOCAL-ONLY second Byron EBB gate (round-2c, supervisor's optional item). The committed gate
 * ({@link IncrementalTrioDigesterByronEbbRealDataTest}) covers the epoch-0 EBB only. Real mainnet
 * chunks 0 and 1 hold the EBBs of epochs 0 and 1 (~14.8 MB and ~18.8 MB of {@code .chunk}, so not
 * vendored: plan §8 item 9). {@link IncrementalTrioDigester#extend} must reproduce, for both, the
 * three published digests of the aggregator's digest list.
 *
 * <p>Reads {@code mainnet-byron-ebb/immutable/0000{0,1}.chunk} (public Mithril CDN, {@code
 * 0000N.tar.zst}) and {@code mainnet-cdb-digests-latest.json} under {@code
 * -Dcardano.bean.mithril.realdata.dir}; skips unless the property is set (opt-in, no default) and
 * they are present.
 */
final class IncrementalTrioDigesterMainnetByronEbbLocalTest {

  /** Opt-in data directory; no default. Unset means every test here is skipped. */
  private static final String PROPERTY = "cardano.bean.mithril.realdata.dir";

  private static final String DIR = System.getProperty(PROPERTY);
  private static final Path DATA = DIR == null || DIR.isBlank() ? null : Path.of(DIR);
  private static final Path IMMUTABLE =
      DATA == null ? null : DATA.resolve("mainnet-byron-ebb/immutable");
  private static final Path DIGESTS =
      DATA == null ? null : DATA.resolve("mainnet-cdb-digests-latest.json");
  private static final ImmutableChunkInfo MAINNET = ImmutableChunkInfo.forNetwork("mainnet");

  @Test
  void extendReproducesThePublishedDigestsOfRealMainnetChunksZeroAndOne(@TempDir Path dir)
      throws IOException {
    assumeTrue(DATA != null, "opt-in: set -D" + PROPERTY + "=<dir> (see package-info)");
    assumeTrue(
        Files.exists(IMMUTABLE.resolve("00000.chunk"))
            && Files.exists(IMMUTABLE.resolve("00001.chunk"))
            && Files.exists(DIGESTS),
        "real mainnet chunks 0-1 not present under " + DATA);

    ImmutableDb db = new ImmutableDb(dir.resolve("db"));
    long blockNo = 0;
    for (int chunk = 0; chunk <= 1; chunk++) {
      List<ImmutableChunk.Block> blocks =
          ImmutableChunk.blocks(Files.readAllBytes(IMMUTABLE.resolve("0000" + chunk + ".chunk")));
      assertTrue(ByronBlock.decode(blocks.get(0).raw()).ebb(), "chunk " + chunk + " opens an EBB");
      for (ImmutableChunk.Block block : blocks) {
        ByronBlock b = ByronBlock.decode(block.raw());
        db.append(
            blockNo++,
            b.absoluteSlot(MAINNET.numRegularBlocks()),
            b.hash(),
            new byte[] {0},
            block.raw());
      }
    }
    // Seal chunk 1: a filler block landing in chunk 2 (extend never inspects a sealing block).
    byte[] filler = new byte[32];
    java.util.Arrays.fill(filler, (byte) 0x99);
    db.append(
        blockNo,
        MAINNET.firstSlotOfChunk(2),
        filler,
        new byte[] {0},
        new byte[] {(byte) 0x82, 0x06, (byte) 0x82, 0x43, 0x10, 0x11, 0x12, 0x40});

    List<CardanoDatabaseDigests.Entry> published =
        CardanoDatabaseDigests.parse(Files.readAllBytes(DIGESTS));
    try (FileImmutableDigestCache cache =
        FileImmutableDigestCache.open(dir.resolve("mithril"), 764824073)) {
      assertEquals(2, new IncrementalTrioDigester(MAINNET).extend(db, cache));
      for (CardanoDatabaseDigests.Entry e : published) {
        if (e.number() > 1) {
          continue;
        }
        ImmutableDigestCache.DigestKind kind =
            e.fileName().endsWith(".chunk")
                ? ImmutableDigestCache.DigestKind.CHUNK
                : e.fileName().endsWith(".primary")
                    ? ImmutableDigestCache.DigestKind.PRIMARY
                    : ImmutableDigestCache.DigestKind.SECONDARY;
        assertEquals(
            e.digestHex(),
            HexFormat.of().formatHex(cache.digest(e.number(), kind).orElseThrow()),
            e.fileName());
      }
    }
  }
}
