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

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The shard-parallel UTxO fold (M8-net #29) must be <b>bit-equivalent</b> to the serial fold. The
 * mutation is split across {@link ShardedCoinUtxoMap#SHARDS} shards keyed by tx-id, with each shard
 * applying its keys' ops in chain order — correct because an output and every input that spends it
 * share a shard. This pins that equivalence: the same real segwit blocks, replayed serially and
 * shard-parallel, yield identical UTxO size, tx counts, and conservation/witness results.
 */
final class ShardedParallelFoldEquivalenceTest {

  private static List<byte[]> previewAlonzoBlocks() throws IOException {
    try (InputStream in =
        ShardedParallelFoldEquivalenceTest.class.getResourceAsStream(
            "/immutable/preview-alonzo-head.cbor")) {
      if (in == null) {
        throw new IllegalStateException("fixture /immutable/preview-alonzo-head.cbor not found");
      }
      List<byte[]> blocks = new ArrayList<>();
      for (ImmutableChunk.Block b : ImmutableChunk.blocks(in.readAllBytes())) {
        blocks.add(b.raw());
      }
      return blocks;
    }
  }

  @Test
  void shardParallelFoldMatchesSerialFold() throws IOException {
    List<byte[]> blocks = previewAlonzoBlocks();

    MultiEraReplay parallel = new MultiEraReplay(2_000_000L, 1 << 16); // default: shard-parallel
    MultiEraReplay serial = new MultiEraReplay(2_000_000L, 1 << 16);
    serial.forceSerialFold(true);

    // One all-segwit batch ⇒ the parallel instance takes the shard-parallel fold, the other serial.
    parallel.applyBlocks(blocks);
    serial.applyBlocks(blocks);

    assertEquals(serial.utxoSize(), parallel.utxoSize(), "final UTxO size must match");
    assertEquals(serial.txApplied(), parallel.txApplied(), "applied-tx count must match");
    assertEquals(
        serial.conservationChecked(),
        parallel.conservationChecked(),
        "conservation-checked count must match");
    assertEquals(
        serial.conservationViolations(),
        parallel.conservationViolations(),
        "conservation violations must match");
    assertEquals(
        serial.witnessViolations(), parallel.witnessViolations(), "witness violations must match");
  }

  @Test
  void perBlockAndBatchedAgree() throws IOException {
    // The shard-parallel batch fold must also equal applying each block on its own (block-at-a-time
    // takes the same shard-parallel path per single-block batch).
    List<byte[]> blocks = previewAlonzoBlocks();
    MultiEraReplay batched = new MultiEraReplay(2_000_000L, 1 << 16);
    MultiEraReplay perBlock = new MultiEraReplay(2_000_000L, 1 << 16);

    batched.applyBlocks(blocks);
    for (byte[] b : blocks) {
      perBlock.applyBlock(b);
    }

    assertEquals(perBlock.utxoSize(), batched.utxoSize());
    assertEquals(perBlock.txApplied(), batched.txApplied());
    assertEquals(perBlock.conservationViolations(), batched.conservationViolations());
  }
}
