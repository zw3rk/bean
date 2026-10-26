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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * S7-R5-C1 — both {@link LeiosAnnouncementBlockSink} and {@link EbFoldingBlockSink} preserve the
 * parallel boot replay's {@link PreDecodedBlock} on announcing-only Dijkstra blocks instead of
 * dropping to the 2-arg {@code applyBlock(point, rawBlock)} path (which forced the downstream
 * composite to re-decode {@code rawBlock} on the fold thread).
 */
final class Regression_r5_leios_announcement_forwards_predecoded {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void applyDecodedReachesTheDelegateAsDecoded() {
    RecordingSink delegate = new RecordingSink();
    LeiosAnnouncementBlockSink sink = new LeiosAnnouncementBlockSink(delegate, () -> null);
    LedgerPoint point = new LedgerPoint(42L, new byte[32]);
    byte[] raw = new byte[] {0x01, 0x02};
    PreDecodedBlock pre = PreDecodedBlock.reDecode(point, raw, List.of());

    sink.applyDecoded(pre);

    assertSame(pre, delegate.lastDecoded, "the shared predecode flows through as decoded");
    assertNull(delegate.lastRawPoint, "the raw path is not touched");
  }

  @Test
  void ebFoldingSinkRegistersAnnouncerAndForwardsPredecodedWithoutRawFallback() {
    byte[] ebHash = filled(32, 0x3C);
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(ebHash, 1082),
            false,
            null,
            List.of());
    LedgerPoint point = new LedgerPoint(100L, announcer.headerHash());
    PreDecodedBlock pre =
        new PreDecodedBlock(
            point,
            announcer.block(),
            List.of(),
            true,
            BlockView.decode(announcer.block()),
            null,
            null);

    RecordingSink delegate = new RecordingSink();
    List<EbFoldingBlockSink.Announced> prefetched = new ArrayList<>();
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(delegate, EbFoldingBlockSink.ClosureResolver.NONE);
    sink.setClosurePrefetcher(
        (announceSlot, ebHashArg) ->
            prefetched.add(new EbFoldingBlockSink.Announced(announceSlot, ebHashArg)));

    sink.applyDecoded(pre);

    assertEquals(1, prefetched.size(), "announcer is registered and prefetched from pre.view()");
    assertEquals(100L, prefetched.get(0).announceSlot());
    assertArrayEquals(ebHash, prefetched.get(0).ebHash());
    assertSame(pre, delegate.lastDecoded, "announcing RB forwards pre-decoded carrier to delegate");
    assertNull(delegate.lastRawPoint, "announcing RB does not drop to raw applyBlock");
  }

  private static final class RecordingSink implements BlockSink {
    LedgerPoint lastRawPoint;
    PreDecodedBlock lastDecoded;

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      lastRawPoint = point;
    }

    @Override
    public void applyDecoded(PreDecodedBlock pre) {
      lastDecoded = pre;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }
}
