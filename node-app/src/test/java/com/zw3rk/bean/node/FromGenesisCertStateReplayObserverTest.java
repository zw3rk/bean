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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS93 diagnostic: the from-genesis replay consults the replay certificate observer for every
 * certificate it walks (so a journaling verifier records a real verdict), and its accept-all
 * posture is unchanged whatever the observer answers.
 */
final class FromGenesisCertStateReplayObserverTest {

  private static final long ANNOUNCE_SLOT = 200L;
  private static final long CERT_SLOT = 214L;
  private static final byte[] CERT = SyntheticLeiosBlocks.wellFormedCertificate();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @AfterEach
  void clear() {
    FromGenesisCertStateReplay.setReplayCertObserver(null);
  }

  /** Records each fold: whether it carried the certified closure. */
  private static final class RecordingSink implements BlockSink {
    final List<Integer> closureSizes = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      closureSizes.add(-1);
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> ebTxs) {
      closureSizes.add(ebTxs.size());
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  private static SyntheticLeiosBlocks.Built announcer() {
    return SyntheticLeiosBlocks.v2Block(
        0,
        ANNOUNCE_SLOT,
        new byte[32],
        SyntheticLeiosBlocks.announcement(filled(32, 0x0E), 1082),
        false,
        null,
        List.of());
  }

  private static ChainDb chainWithCertRb(Path dir, SyntheticLeiosBlocks.Built announcer) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    db.addBlock(
        new ChainDb.Block(
            0,
            ANNOUNCE_SLOT,
            announcer.headerHash(),
            new byte[0],
            new byte[] {0},
            announcer.block()));
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            1, CERT_SLOT, announcer.headerHash(), null, true, CERT, List.of());
    db.addBlock(
        new ChainDb.Block(
            1,
            CERT_SLOT,
            certRb.headerHash(),
            announcer.headerHash(),
            new byte[] {1},
            certRb.block()));
    return db;
  }

  @Test
  void theReplayConsultsTheObserverAndStillFoldsTheClosure(@TempDir Path dir) {
    SyntheticLeiosBlocks.Built announcer = announcer();
    List<long[]> slots = new ArrayList<>();
    List<byte[]> parents = new ArrayList<>();
    List<byte[]> certs = new ArrayList<>();
    FromGenesisCertStateReplay.setReplayCertObserver(
        new EbFoldingBlockSink.CertVerifier() {
          @Override
          public EbFoldingBlockSink.CertVerdict verify(byte[] cert, byte[] parent) {
            throw new AssertionError("the replay must pass the parent's slot");
          }

          @Override
          public EbFoldingBlockSink.CertVerdict verify(
              byte[] cert, byte[] parent, long parentSlot) {
            certs.add(cert);
            parents.add(parent);
            slots.add(new long[] {parentSlot});
            return EbFoldingBlockSink.CertVerdict.INVALID; // must NOT change the replay's fold
          }
        });
    RecordingSink sink = new RecordingSink();
    try (ChainDb db = chainWithCertRb(dir, announcer)) {
      FromGenesisCertStateReplay.rebuildThrough(
          db, sink, (slot, eb) -> Optional.of(List.of(filled(8, 0x01))), null);
    }
    assertEquals(1, certs.size(), "one certificate walked, one consultation");
    assertArrayEquals(announcer.headerHash(), parents.get(0));
    assertEquals(ANNOUNCE_SLOT, slots.get(0)[0], "the announcing parent's slot fixes the epoch");
    assertEquals(
        List.of(-1, 1), sink.closureSizes, "accept-all: the CertRB still folds its closure");
  }

  @Test
  void withoutAnObserverTheReplayIsUnchanged(@TempDir Path dir) {
    RecordingSink sink = new RecordingSink();
    try (ChainDb db = chainWithCertRb(dir, announcer())) {
      FromGenesisCertStateReplay.rebuildThrough(
          db, sink, (slot, eb) -> Optional.of(List.of(filled(8, 0x01))), null);
    }
    assertEquals(List.of(-1, 1), sink.closureSizes);
  }
}
