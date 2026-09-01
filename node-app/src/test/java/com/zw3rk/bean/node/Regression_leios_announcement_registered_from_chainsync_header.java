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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import com.zw3rk.bean.node.leios.LeiosTestStake;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * An announcing RB was registered only when its BLOCK was applied ({@code
 * LeiosAnnouncementBlockSink.observe} off the adoption path), but the announcement rides the
 * ChainSync <b>header</b>, which the follow path validates several slots earlier and then discards
 * ({@code MultiPeerFollower}'s {@code RollForward} arm). Measured on magic-164, that adoption lag
 * ran 4-6 slots against a vote window of {@code [announce+3, announce+7]} — so bean entered every
 * window already late, and the deficit was mislabelled as a follow gap ({@code unknown-rb}).
 *
 * <p>This pins the seam the fix needs: register the announcement from the header bytes alone,
 * before any body is fetched. {@code onRbAnnouncement} is {@code computeIfAbsent} per RB hash, so
 * the later adoption-path observation stays correct and idempotent.
 */
final class Regression_leios_announcement_registered_from_chainsync_header {

  private static final LeiosParams PARAMS =
      new LeiosParams(2, 20, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static byte[] pool(int seed) {
    byte[] b = new byte[28];
    java.util.Arrays.fill(b, (byte) seed);
    return b;
  }

  private static LeiosProducerService producer() {
    byte[] p0 = pool(0x10);
    return LeiosProducerService.build(
            0,
            LeiosTestStake.DEVNET_EPOCHS,
            LeiosTestStake.keyed(List.of(new PoolStake(p0, 100))),
            LeiosTestStake.operators(List.of(p0)),
            List.of(p0),
            PARAMS,
            new Mempool(new HashMap<>(), null, -1, 1 << 20),
            new LeiosProducerStore())
        .orElseThrow();
  }

  /** The ns8 ChainSync wire form of a header: {@code [eraIndex, #6.24(header)]}. */
  private static byte[] onTheWire(byte[] headerCbor) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.DIJKSTRA_ERA)
        .writeCborInCbor(headerCbor)
        .toByteArray();
  }

  /**
   * (=) The load-bearing assumption, pinned on its own: what the follow path holds on the wire is
   * byte-identical to what the adoption path decodes out of the fetched block. If this ever stops
   * holding, registering from the header would silently register NOTHING (the decode is
   * best-effort and swallows a shape mismatch), so it must fail loudly here instead.
   */
  @Test
  void wireHeaderCarriesExactlyThePraosHeaderBytesTheBlockDoes() {
    byte[] announcement =
        SyntheticLeiosBlocks.announcement(java.util.Arrays.copyOf(pool(0x20), 32), 4096);
    var built = SyntheticLeiosBlocks.v2Block(1, 700L, null, announcement, false, null, List.of());
    byte[] fromBlock = BlockView.decode(built.block()).headerCbor();
    byte[] fromWire = BlockHeader.decode(onTheWire(fromBlock)).rawHeader();
    assertArrayEquals(
        fromBlock, fromWire, "the ChainSync header must be the same bytes the block carries");
  }

  /**
   * (+) The fix: the announcement registers from the header alone, with no block ever applied. The
   * synthetic block exists only to mint a well-formed header; it is never handed to a sink.
   */
  @Test
  void announcementRegistersFromTheHeaderBeforeAnyBlockIsApplied() {
    LeiosProducerService svc = producer();
    byte[] ebHash = java.util.Arrays.copyOf(pool(0x20), 32);
    byte[] announcement = SyntheticLeiosBlocks.announcement(ebHash, 4096);
    var built = SyntheticLeiosBlocks.v2Block(1, 700L, null, announcement, false, null, List.of());
    BlockHeader header = BlockHeader.decode(onTheWire(BlockView.decode(built.block()).headerCbor()));

    assertTrue(header.isDijkstra() && header.hasLeiosHeaderExtension(), "fixture must be Leios v2");
    assertEquals(0, svc.rbAnnouncementsObserved(), "nothing registered before the header arrives");

    LeiosAnnouncementBlockSink.observeHeader(svc, header.slot(), header.headerHash(), header.rawHeader());

    assertEquals(
        1, svc.rbAnnouncementsObserved(), "the header alone must register the announcing RB");
  }

  /**
   * (-) A Leios-format header that announces nothing must register nothing. The 12-field extension
   * says the FORMAT is present, not that this RB announces — gating on the field count alone would
   * open a context for every plain block on the chain.
   */
  @Test
  void leiosFormatHeaderWithoutAnAnnouncementRegistersNothing() {
    LeiosProducerService svc = producer();
    var built = SyntheticLeiosBlocks.v2Block(1, 700L, null, null, false, null, List.of());
    BlockHeader header = BlockHeader.decode(onTheWire(BlockView.decode(built.block()).headerCbor()));

    assertTrue(header.hasLeiosHeaderExtension(), "still the 12-field Leios header_body");

    java.io.ByteArrayOutputStream errBuf = new java.io.ByteArrayOutputStream();
    java.io.PrintStream savedErr = System.err;
    try {
      System.setErr(new java.io.PrintStream(errBuf, true));
      LeiosAnnouncementBlockSink.observeHeader(
          svc, header.slot(), header.headerHash(), header.rawHeader());
    } finally {
      System.setErr(savedErr);
    }

    assertEquals(0, svc.rbAnnouncementsObserved(), "a non-announcing RB opens no voting context");
    // A zero count alone is vacuous: dropping the emptiness guard makes `announcement.get()` throw,
    // the best-effort catch swallows it, and the count stays 0 for entirely the wrong reason. The
    // skip must be CLEAN — no warning — which is what separates "nothing to announce" from
    // "we failed to read the announcement". (A mutation that removed the guard survived without
    // this assertion.)
    assertEquals(
        "", errBuf.toString().trim(), "skipping a non-announcing RB must not log a failure");
  }
}
