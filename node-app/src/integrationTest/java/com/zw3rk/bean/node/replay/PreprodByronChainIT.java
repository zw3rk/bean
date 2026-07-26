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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.ledger.byron.ByronBlock;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Decode and chain-link <b>every</b> Byron block on the real preprod ImmutableDB (genesis-sync
 * M8.5), the era before Shelley. Iterates the Byron-era chunks ({@link ImmutableChunk} yields each
 * {@code [tag, block]} item), decodes it with {@link ByronBlock}, and verifies the spine: every
 * block's {@code prevHash} equals the computed hash of its predecessor, EBB and main alike, from
 * the genesis EBB through to the Byron→Shelley boundary. This is the consensus foundation a
 * from-genesis mainnet sync needs (mainnet's first ~208 epochs are Byron).
 *
 * <p>Opt-in: skipped unless {@code -Dcardano.bean.preprod.immutable=<dir>} resolves (a synced
 * preprod DB). {@code -Dcardano.bean.preprod.byron.chunks=N} bounds the scan (default 4 — preprod's
 * Byron era is chunks 0–3). Verified live: 46 Byron blocks (1 EBB + 45 main), spine intact.
 */
final class PreprodByronChainIT {

  @Test
  void decodesAndChainLinksEveryByronBlock() throws IOException {
    Path immutable = Path.of(System.getProperty("cardano.bean.preprod.immutable", "/nonexistent"));
    Assumptions.assumeTrue(
        Files.isDirectory(immutable),
        "preprod immutable DB not present (set -Dcardano.bean.preprod.immutable=<dir>)");

    int maxChunks = Integer.getInteger("cardano.bean.preprod.byron.chunks", 4);
    long ebbs = 0;
    long mains = 0;
    byte[] prevHash = null; // the running expected predecessor hash
    boolean reachedShelley = false;
    for (int c = 0; c < maxChunks && !reachedShelley; c++) {
      Path chunk = immutable.resolve(String.format("%05d.chunk", c));
      if (!Files.isRegularFile(chunk)) {
        break;
      }
      for (ImmutableChunk.Block raw : ImmutableChunk.blocks(Files.readAllBytes(chunk))) {
        if (raw.eraTag() > 1) {
          reachedShelley = true; // arm ≥ 2 — Byron is done
          break;
        }
        ByronBlock b = ByronBlock.decode(raw.raw());
        if (prevHash != null) {
          assertArrayEquals(
              prevHash, b.prevHash(), "Byron spine: prevHash must equal the predecessor's hash");
        }
        prevHash = b.hash();
        if (b.ebb()) {
          ebbs++;
        } else {
          mains++;
        }
      }
    }

    System.out.printf(
        "[preprod-byron] decoded %d EBB + %d main Byron blocks; spine intact (reachedShelley=%b)%n",
        ebbs, mains, reachedShelley);
    assertTrue(ebbs >= 1, "at least the genesis EBB decoded");
    assertTrue(mains >= 1, "at least one main Byron block decoded");
    assertEquals(32, prevHash.length, "the last Byron block hash is a 32-byte Blake2b-256");
  }
}
