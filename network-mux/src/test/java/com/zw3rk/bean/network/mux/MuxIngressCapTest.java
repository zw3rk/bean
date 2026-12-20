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
package com.zw3rk.bean.network.mux;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * Per-mini-protocol inbound reassembly caps (network hardening, the {@code maximumIngressQueue}
 * defense). Replaces the single blanket 16 MiB cap so a Node-to-Node peer cannot make us buffer 16
 * MiB on a channel whose legitimate ceiling is far smaller. Values verified against upstream {@code
 * cardano-diffusion/Cardano.Network.NodeToNode} ({@code maximumIngressQueue}, +10% margin).
 */
final class MuxIngressCapTest {

  @Test
  void ingressCapsMatchUpstreamMaximumIngressQueue() {
    assertEquals(5_760, MuxChannel.ingressCapFor(0), "Handshake (4*1440)");
    assertEquals(462_000, MuxChannel.ingressCapFor(2), "ChainSync (300*1400*1.1)");
    assertEquals(23_068_694, MuxChannel.ingressCapFor(3), "BlockFetch (max(10*2097154,…)*1.1)");
    assertEquals(721_424, MuxChannel.ingressCapFor(4), "TxSubmission2 (10*(44+65540)*1.1)");
    assertEquals(1_408, MuxChannel.ingressCapFor(8), "KeepAlive (1280*1.1)");
    assertEquals(5_760, MuxChannel.ingressCapFor(10), "PeerSharing (4*1440)");
    assertEquals(
        MuxChannel.MAX_MESSAGE_BYTES,
        MuxChannel.ingressCapFor(MiniProtocolId.LEIOS_ANNOUNCE.number()),
        "LeiosAnnounce provisional");
    assertEquals(
        MuxChannel.MAX_MESSAGE_BYTES,
        MuxChannel.ingressCapFor(MiniProtocolId.LEIOS_BLOCK_NOTIFY.number()),
        "LeiosBlockNotify provisional");
    assertEquals(
        MuxChannel.MAX_MESSAGE_BYTES,
        MuxChannel.ingressCapFor(MiniProtocolId.LEIOS_FETCH.number()),
        "LeiosFetch provisional");
    assertEquals(
        MuxChannel.MAX_MESSAGE_BYTES,
        MuxChannel.ingressCapFor(MiniProtocolId.LEIOS_VOTES.number()),
        "LeiosVotes provisional");
    assertEquals(220_000, MuxChannel.ingressCapFor(16), "PerasCert (10*20000*1.1)");
    assertEquals(55_000, MuxChannel.ingressCapFor(17), "PerasVote (50*1000*1.1)");
    assertEquals(220_000, MuxChannel.ingressCapFor(MiniProtocolId.PERAS_CERT.number()));
    assertEquals(55_000, MuxChannel.ingressCapFor(MiniProtocolId.PERAS_VOTE.number()));
    // Node-to-Client protocols (LocalChainSync 5, LocalTxSubmission 6, LocalStateQuery 7,
    // LocalTxMonitor 9) and unknown ids keep the generous blanket — LSQ whole-UTxO results are big.
    assertEquals(MuxChannel.MAX_MESSAGE_BYTES, MuxChannel.ingressCapFor(7), "LocalStateQuery");
    assertEquals(MuxChannel.MAX_MESSAGE_BYTES, MuxChannel.ingressCapFor(99), "unknown id");
  }

  @Test
  void blockFetchCapExceedsTheOldBlanketSoLargeMainnetBlocksStillFit() {
    // The old single 16 MiB cap was actually *tighter* than upstream's BlockFetch ingress queue —
    // a large mainnet block + pipelining could have over-run it. The per-protocol cap raises it.
    assertTrue(
        MuxChannel.ingressCapFor(3) > MuxChannel.MAX_MESSAGE_BYTES,
        "BlockFetch cap must exceed the old 16 MiB blanket");
  }

  @Test
  void chainSyncChannelTearsDownAboveItsCapButToleratesLegitTraffic() {
    int cap = MuxChannel.ingressCapFor(2); // 462_000
    MuxChannel ok = new MuxChannel(null, 2, true, cap);
    assertDoesNotThrow(() -> ok.deliver(new byte[400_000], 0, 400_000), "under the ChainSync cap");

    MuxChannel over = new MuxChannel(null, 2, true, cap);
    assertThrows(
        MuxException.class,
        () -> over.deliver(new byte[cap + 1], 0, cap + 1),
        "over the ChainSync cap tears the channel down");
  }

  @Test
  void keepAliveChannelCapsTight() {
    // A KeepAlive message is a few bytes; 1408 is plenty for legit traffic but tears down a flood.
    MuxChannel channel = new MuxChannel(null, 8, false, MuxChannel.ingressCapFor(8));
    assertThrows(
        MuxException.class,
        () -> channel.deliver(new byte[2048], 0, 2048),
        "a KeepAlive channel must not buffer 2 KiB of un-decoded bytes");
  }
}
