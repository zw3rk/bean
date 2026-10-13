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

import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * WS97 — {@link EbFoldingBlockSink#decodeHeaderAnnouncement}: the header-only announcement decode
 * that lets a follower start a closure prefetch at ChainSync header-receipt time, before the block
 * body is fetched at all. Verified against the SAME synthetic Dijkstra headers {@link
 * SyntheticLeiosBlocks} already builds for {@link EbFoldingBlockSinkClosurePrefetchTest} (the
 * apply-time trigger), so the two decode paths are proven to agree on the same bytes.
 */
final class EbFoldingBlockSinkHeaderAnnouncementTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** The verbatim {@code [header_body, body_signature]} bytes, as ChainSync's header carries. */
  private static byte[] praosHeaderCbor(byte[] block) {
    return BlockView.decode(block).headerCbor();
  }

  @Test
  void decodesTheAnnouncementFromTheHeaderAlone() {
    byte[] ebHash = filled(32, 0x0E);
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(ebHash, 1082),
            false,
            null,
            List.of());

    EbFoldingBlockSink.Announced announced =
        EbFoldingBlockSink.decodeHeaderAnnouncement(praosHeaderCbor(announcer.block()));

    assertEquals(100, announced.announceSlot());
    assertArrayEquals(ebHash, announced.ebHash());
  }

  @Test
  void aPlainNonAnnouncingHeaderDecodesToNull() {
    SyntheticLeiosBlocks.Built plain =
        SyntheticLeiosBlocks.v2Block(2, 120, filled(32, 1), null, false, null, List.of());

    assertNull(EbFoldingBlockSink.decodeHeaderAnnouncement(praosHeaderCbor(plain.block())));
  }

  @Test
  void aCertifyingHeaderWithNoAnnouncementDecodesToNull() {
    // A certifying RB certifies its PARENT's announcement; it carries none of its own.
    SyntheticLeiosBlocks.Built certifier =
        SyntheticLeiosBlocks.v2Block(
            3,
            130,
            filled(32, 2),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());

    assertNull(EbFoldingBlockSink.decodeHeaderAnnouncement(praosHeaderCbor(certifier.block())));
  }

  @Test
  void garbageBytesDecodeToNullRatherThanThrowing() {
    assertNull(EbFoldingBlockSink.decodeHeaderAnnouncement(new byte[] {(byte) 0xFF, 0x00, 0x01}));
    assertNull(EbFoldingBlockSink.decodeHeaderAnnouncement(new byte[0]));
  }

  @Test
  void agreesWithTheApplyTimeDecodeOnTheSameBytes() {
    // Belt and braces: the header-time path (PraosHeader.decode on the bare header) and the
    // apply-time path (EbFoldingBlockSink.applyBlock, via leiosHeaderFacts on the whole block) must
    // never disagree about the SAME announcing RB, or the prefetch pool's dedup-by-EB-hash could
    // silently diverge between the two triggers.
    byte[] ebHash = filled(32, 0x2A);
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            5,
            500,
            filled(32, 3),
            SyntheticLeiosBlocks.announcement(ebHash, 2048),
            false,
            null,
            List.of());

    EbFoldingBlockSink.Announced fromHeader =
        EbFoldingBlockSink.decodeHeaderAnnouncement(praosHeaderCbor(announcer.block()));

    java.util.List<EbFoldingBlockSink.Announced> fromApply = new java.util.ArrayList<>();
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            new com.zw3rk.bean.consensus.runtime.BlockSink() {
              @Override
              public void applyBlock(
                  com.zw3rk.bean.ledger.conway.LedgerPoint point, byte[] rawBlock) {}

              @Override
              public void rollbackTo(com.zw3rk.bean.ledger.conway.LedgerPoint point) {}
            },
            EbFoldingBlockSink.ClosureResolver.NONE);
    sink.setClosurePrefetcher(
        (announceSlot, ebHashArg) ->
            fromApply.add(new EbFoldingBlockSink.Announced(announceSlot, ebHashArg)));
    sink.applyBlock(
        new com.zw3rk.bean.ledger.conway.LedgerPoint(500, announcer.headerHash()),
        announcer.block());

    assertEquals(1, fromApply.size());
    assertEquals(fromApply.get(0).announceSlot(), fromHeader.announceSlot());
    assertArrayEquals(fromApply.get(0).ebHash(), fromHeader.ebHash());
  }
}
