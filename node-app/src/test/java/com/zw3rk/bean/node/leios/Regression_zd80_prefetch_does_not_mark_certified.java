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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.storage.EbTxStore;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD80: the closure prefetch pool asked the LIVE resolver "is this closure held?" at ANNOUNCE time,
 * and the live resolver marks every EB it is asked about certified in the durable sidecar, so an
 * announced-but-never-certified EB was never collected by {@code pruneUncertifiedBelow}.
 */
final class Regression_zd80_prefetch_does_not_mark_certified {

  private static final byte[] EB = new byte[32];

  private static EbTxStore sidecar(Path dir) {
    EbTxStore s = new EbTxStore(dir);
    s.put(100L, EB, List.of(new byte[] {1, 2, 3}));
    s.markCertifiedSetComplete();
    return s;
  }

  /** (+) the peek resolver reports a durable closure held and leaves the EB uncertified. */
  @Test
  void peekDoesNotProtectAnUncertifiedEb(@TempDir Path dir) throws Exception {
    try (EbTxStore s = sidecar(dir)) {
      EbFoldingBlockSink.ClosureResolver peek =
          LeiosSidecarClosures.peek(EbFoldingBlockSink.ClosureResolver.NONE, s);
      assertTrue(peek.resolve(100L, EB).isPresent(), "a durable closure is reported as held");
      assertEquals(1, s.pruneUncertifiedBelow(1_000L), "never certified, so it is collected");
    }
  }

  /** (+) the prefetch pool wired with the peek resolver does not mark what it is asked about. */
  @Test
  void aPoolOverPeekLeavesTheEbCollectable(@TempDir Path dir) throws Exception {
    try (EbTxStore s = sidecar(dir)) {
      LeiosClosurePrefetchPool pool =
          new LeiosClosurePrefetchPool(
              (slot, hash) -> false,
              LeiosSidecarClosures.peek(EbFoldingBlockSink.ClosureResolver.NONE, s),
              null,
              1,
              1);
      pool.schedule(100L, EB);
      assertEquals(1, s.pruneUncertifiedBelow(1_000L));
    }
  }

  /** (-) the live resolver DOES mark: this is what the announce-time call used to trigger. */
  @Test
  void theLiveResolverMarksCertified(@TempDir Path dir) throws Exception {
    try (EbTxStore s = sidecar(dir)) {
      Optional<List<byte[]>> held =
          LeiosSidecarClosures.live(EbFoldingBlockSink.ClosureResolver.NONE, s).resolve(100L, EB);
      assertTrue(held.isPresent());
      assertEquals(0, s.pruneUncertifiedBelow(1_000L), "marked certified, so it is kept");
    }
  }
}
