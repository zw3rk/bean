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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A later announcement of an already-held EB hash at another slot must not hide the held closure
 * from the fold's resolver. The EB hash is the identity; the announce slot is mutable peer input.
 *
 * <p>Haskell: no counterpart. EB announce/closure handling is CIP-0164 consensus code, not in
 * cardano-ledger at the pin (upstream-pin a8202cd7f3) nor in the relays' conway-1.22.1.0; neither
 * tree has a rule that discards a held closure on a slot change.
 */
final class LeiosProducerServiceRetargetedAnnounceTest {

  private static final LeiosParams PARAMS =
      new LeiosParams(2, 4, 4, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static LeiosProducerService service(byte[] poolId) {
    Mempool mempool = new Mempool(Map.of(), null, -1, 1 << 20);
    List<PoolStake> dist = List.of(new PoolStake(poolId, 1000));
    return LeiosProducerService.build(
            0,
            LeiosTestStake.DEVNET_EPOCHS,
            LeiosTestStake.keyed(dist),
            LeiosTestStake.operators(List.of(poolId)),
            List.of(poolId),
            PARAMS,
            mempool,
            new LeiosProducerStore())
        .orElseThrow();
  }

  @Test
  void aRetargetedAnnounceSlotDoesNotHideAHeldClosure() {
    LeiosProducerService svc = service(fill(28, 0xA1));
    LeiosFollowSink sink = svc.sink();
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(fill(32, 0x11), 120)));
    List<byte[]> txs = List.of(fill(48, 0x51));

    sink.announced(new LeiosAnnounce.BlockAnnouncement(100, eb.id(), 0));
    sink.ebFetched(eb, txs);
    // A peer re-announces the same EB at the certifying block's slot.
    sink.announced(new LeiosAnnounce.BlockAnnouncement(200, eb.id(), 0));

    assertArrayEquals(txs.get(0), svc.ebTxsFor(200, eb.id()).orElseThrow().get(0));
    assertArrayEquals(txs.get(0), svc.ebTxsFor(100, eb.id()).orElseThrow().get(0));
  }

  @Test
  void aDifferentEbHashStillResolvesToNothing() {
    LeiosProducerService svc = service(fill(28, 0xA1));
    LeiosFollowSink sink = svc.sink();
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(fill(32, 0x11), 120)));
    sink.announced(new LeiosAnnounce.BlockAnnouncement(100, eb.id(), 0));
    sink.ebFetched(eb, List.of(fill(48, 0x51)));
    assertTrue(svc.ebTxsFor(100, fill(32, 0x7E)).isEmpty());
  }
}
