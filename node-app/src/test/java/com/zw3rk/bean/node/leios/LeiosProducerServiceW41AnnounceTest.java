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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferDiscipline;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.node.LeiosAnnouncementBlockSink;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * LF4 (w41 step 4): the producer's endorser-block (EB) publication path announces before it offers.
 *
 * <p>The rule, ouroboros-consensus {@code 5cc95f4c} (rc-2026w41): the forge hands its own EB to the
 * announcement handler first, then the body, then the closure ({@code onForgedLeiosEb}, {@code
 * ouroboros-consensus/src/ouroboros-consensus/LeiosDemoLogic.hs:2385-2447}); a LeiosNotify server
 * offers only a point it announced on that connection, once per part ({@code
 * ouroboros-consensus-diffusion/.../Ouroboros/Consensus/Network/NodeToNode.hs:886-907}), with the
 * reference-list size ({@code encodeLeiosEbSize}, {@code
 * Ouroboros/Consensus/Leios/Types.hs:269-272}). The announcement carries the announcing header as
 * {@code [eraIdx, #6.24(header)]} ({@code NodeToNode.hs:1070-1077, 1089-1090}). bean deposits the
 * EB before the header exists ({@code prepareOverflow}), so the header, published when the block is
 * forged, releases the offers. The w36 line ({@code cbd10033}) has no announcement message from
 * bean and offers the closure size; that stays. The cardano-ledger trees the remediation pins carry
 * no Leios mini-protocol.
 */
final class LeiosProducerServiceW41AnnounceTest {

  private static final LeiosParams PARAMS =
      new LeiosParams(2, 20, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  /** Above the default lead (3600) over an Origin immutable tip, so the lead lets offers out. */
  private static final long SLOT = 4_242L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A minimal standalone Conway tx spending {@code inputId#0} (as LeiosDemoWireLoopbackTest). */
  private static byte[] standaloneTx(byte[] inputId, long coin) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(coin)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static Mempool mempoolWith(byte[]... inputIds) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] in : inputIds) {
      tip.put(new Transaction.Input(in, 0), UtxoEntry.ofCoin(5000));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    for (byte[] in : inputIds) {
      mempool.add(Mempool.Tx.decode(standaloneTx(in, 5000)));
    }
    return mempool;
  }

  private static LeiosProducerService producer() {
    byte[] pool = new byte[28];
    for (int i = 0; i < pool.length; i++) {
      pool[i] = (byte) i;
    }
    return LeiosProducerService.build(
            0,
            LeiosTestStake.DEVNET_EPOCHS,
            LeiosTestStake.keyed(List.of(new PoolStake(pool, 100))),
            LeiosTestStake.operators(List.of(pool)),
            List.of(pool),
            PARAMS,
            mempoolWith(filled(32, 0x0A), filled(32, 0x0B)),
            new LeiosProducerStore())
        .orElseThrow();
  }

  /** The forged EB's demo point, its closure bytes, and the block whose header announces it. */
  private record Forged(
      DemoPoint point, long announcedSize, long closureBytes, SyntheticLeiosBlocks.Built block) {}

  private static Forged forge(LeiosProducerService svc) {
    EndorserBlock eb = svc.onForgeTick(SLOT).orElseThrow();
    DemoLeiosFetch.Block demo = LeiosProducerService.toDemoBlock(eb);
    DemoPoint point = new DemoPoint(SLOT, demo.computeEbHash());
    long announcedSize = DemoLeiosFetch.announcedEbSize(demo.references());
    SyntheticLeiosBlocks.Built block =
        SyntheticLeiosBlocks.v2Block(
            1,
            SLOT,
            filled(32, 0x11),
            SyntheticLeiosBlocks.announcement(point.ebHash(), announcedSize),
            false,
            null,
            List.of());
    return new Forged(point, announcedSize, demo.totalTxBytes(), block);
  }

  private static DemoLeiosNotify.Votes votes(int seed) {
    return new DemoLeiosNotify.Votes(
        List.of(new DemoLeiosNotify.Vote(filled(32, seed), seed, filled(48, seed))));
  }

  @Test
  @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(+) W41: the forged block's announcement goes out first, then the EB's offers")
  void w41ForgedAnnouncementThenOffers() throws Exception {
    LeiosProducerService svc = producer();
    LeiosRelayStore store = svc.enableDemoWire();
    svc.setDemoWireGeneration(WireGeneration.W41);
    DemoLeiosNotifyServer.Source subscriber = store.notificationSource(WireGeneration.W41);

    Forged forged = forge(svc);
    LeiosAnnouncementBlockSink.observeForged(
        svc, SLOT, forged.block().headerHash(), forged.block().block());

    DemoLeiosNotify.BlockAnnouncement announcement =
        assertInstanceOf(DemoLeiosNotify.BlockAnnouncement.class, subscriber.next());
    assertEquals(forged.point(), LeiosOfferDiscipline.announcedPoint(announcement).orElseThrow());
    BlockHeader header = BlockHeader.decode(announcement.rbHeader());
    assertEquals(BlockHeader.DIJKSTRA_ERA, header.eraIndex(), "[7, #6.24(header)]");
    assertArrayEquals(
        forged.block().headerHash(), header.headerHash(), "the forged block's own header");

    assertEquals(
        new DemoLeiosNotify.BlockOffer(forged.point(), forged.announcedSize()),
        subscriber.next(),
        "offered with the size the header announces: the reference-list size");
    assertEquals(new DemoLeiosNotify.BlockTxsOffer(forged.point()), subscriber.next());
  }

  @Test
  @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  @DisplayName("(=) W36 (the default): no announcement is published; the w36 offers are unchanged")
  void w36PublishesNoAnnouncement() throws Exception {
    LeiosProducerService svc = producer();
    LeiosRelayStore store = svc.enableDemoWire();
    DemoLeiosNotifyServer.Source w36 = store.notificationSource();
    DemoLeiosNotifyServer.Source w41 = store.notificationSource(WireGeneration.W41);

    Forged forged = forge(svc);
    LeiosAnnouncementBlockSink.observeForged(
        svc, SLOT, forged.block().headerHash(), forged.block().block());
    assertFalse(svc.announceForgedBlock(forged.block().block()), "nothing to publish under W36");
    DemoLeiosNotify.Votes sentinel = votes(5);
    store.putVotes(sentinel.votes());

    assertEquals(
        new DemoLeiosNotify.BlockOffer(forged.point(), forged.closureBytes()),
        w36.next(),
        "the w36 offer states the closure bytes, as before");
    assertEquals(new DemoLeiosNotify.BlockTxsOffer(forged.point()), w36.next());
    assertEquals(sentinel, w36.next());
    assertEquals(sentinel, w41.next(), "nothing was announced, so nothing is offered under W41");
  }
}
