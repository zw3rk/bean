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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * A throwaway inspector: prints the first block the devnet rolls forward to (block number, slot,
 * and its {@code prev_hash}) — so we know the genesis-successor linkage a forged genesis successor
 * must use. Skipped when the devnet is unreachable.
 *
 * <p>Live-network test. Opt-in: set {@code BEAN_IT_LIVE=1} (or {@code -Dcardano.bean.it.live=true},
 * or run {@code make integration-check-live}); otherwise it is skipped. With live mode on it is
 * skipped only if the endpoint is unreachable.
 */
@ExtendWith(LiveNetwork.class)
final class DevnetInspectIT {

  @Test
  @Timeout(60)
  void printsGenesisSuccessorPrevHash() {
    byte[] ns8 = null;
    try (Mux mux = Mux.connectTcp("127.0.0.1", 3001, 10_000)) {
      HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), 42L);
      ChainSyncClient cs = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
      cs.findIntersect(List.of(Point.ORIGIN));
      for (int i = 0; i < 100 && ns8 == null; i++) {
        if (cs.requestNext() instanceof ChainSyncMessage.RollForward f) {
          ns8 = f.header();
        }
      }
    } catch (MuxException unreachable) {
      Assumptions.abort("devnet unreachable: " + unreachable.getMessage());
      return;
    }
    Assumptions.assumeTrue(ns8 != null, "no block rolled forward");

    BlockHeader h = BlockHeader.decode(ns8);
    CborReader r = new CborReader(MemorySegment.ofArray(h.rawHeader()));
    r.readArrayHeader(); // [header_body, kes_sig]
    CborReader hb =
        new CborReader(MemorySegment.ofArray(r.readRawItem().toArray(ValueLayout.JAVA_BYTE)));
    hb.readArrayHeader();
    long blockNo = hb.readUInt();
    long slot = hb.readUInt();
    String prev =
        hb.peekMajorType() == 7
            ? "null"
            : HexFormat.of().formatHex(hb.readByteString().toArray(ValueLayout.JAVA_BYTE));
    System.out.println(
        "[DevnetInspectIT] first block: blockNo="
            + blockNo
            + " slot="
            + slot
            + " prev_hash="
            + prev);
  }
}
