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
import com.zw3rk.bean.network.protocols.era.Era;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The zero-copy chunk path ({@link MultiEraReplay#applyChunkSlices}, lever #20) must be
 * <b>semantically identical</b> to the copying path ({@link MultiEraReplay#applyBlocks}): same
 * decoded transactions, same UTXOW/value-conservation outcome, same UTxO mutation. Both decode the
 * same verbatim bytes through the same core, so any divergence would be a bug in the slice
 * plumbing. Driven over a real Alonzo (segwit) chunk so the witness + body decode paths are
 * exercised, not just Byron carry.
 */
final class MultiEraReplayPathEquivalenceTest {

  private static byte[] previewAlonzoHead() throws IOException {
    try (InputStream in =
        MultiEraReplayPathEquivalenceTest.class.getResourceAsStream(
            "/immutable/preview-alonzo-head.cbor")) {
      if (in == null) {
        throw new IllegalStateException("fixture /immutable/preview-alonzo-head.cbor not found");
      }
      return in.readAllBytes();
    }
  }

  @Test
  void applyChunkSlicesMatchesApplyBlocks() throws IOException {
    byte[] chunk = previewAlonzoHead();
    List<ImmutableChunk.Block> blocks = ImmutableChunk.blocks(chunk);
    List<byte[]> raws = blocks.stream().map(ImmutableChunk.Block::raw).toList();
    List<ImmutableChunk.BlockSlice> slices =
        ImmutableChunk.blockSlices(MemorySegment.ofArray(chunk));

    // Two fresh, identically-seeded replays (unseeded here: the chunk is the chain start, so inputs
    // do not resolve — both paths see the same unresolved state, so every counter must agree).
    MultiEraReplay viaBytes = new MultiEraReplay(2_000_000L);
    MultiEraReplay viaSlices = new MultiEraReplay(2_000_000L);
    viaBytes.applyBlocks(raws);
    viaSlices.applyChunkSlices(slices);

    assertEquals(viaBytes.txApplied(), viaSlices.txApplied(), "txApplied");
    assertEquals(viaBytes.byronTxApplied(), viaSlices.byronTxApplied(), "byronTxApplied");
    assertEquals(
        viaBytes.conservationChecked(), viaSlices.conservationChecked(), "conservationChecked");
    assertEquals(viaBytes.witnessViolations(), viaSlices.witnessViolations(), "witnessViolations");
    assertEquals(
        viaBytes.conservationViolations(),
        viaSlices.conservationViolations(),
        "conservationViolations");
    assertEquals(viaBytes.danglingInputs(), viaSlices.danglingInputs(), "danglingInputs");
    assertEquals(viaBytes.utxoSize(), viaSlices.utxoSize(), "utxoSize");

    // Sanity: the fixture really is 3 Alonzo (segwit, arm 5) blocks — so the slice path above
    // exercised the segwit decode (header + bodies + witness-set items), not just Byron carry.
    // (These chain-start blocks carry no transactions, so every counter above is a real 0 == 0.)
    assertEquals(3, slices.size());
    for (ImmutableChunk.BlockSlice s : slices) {
      assertEquals(Optional.of(Era.ALONZO), Era.forBlockArm(s.eraTag()));
    }
  }
}
