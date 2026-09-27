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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * <b>BEAN-AR2-26, the seeding half</b> — the mempool's phase-2 protocol major is seeded at boot
 * and follows the one-shot enactor, not only the opt-in recurring sink; and a from-genesis
 * magic-164 mempool ends on PV12 once its tip is Dijkstra.
 *
 * <p>Also pins the one-shot sink's L-ENACT2 order: the N2C-served blob is committed after every
 * other consumer, so a throw part-way never leaves N2C announcing pparams that validation and
 * admission do not use.
 */
final class Regression_bean_ar2_26_mempool_major_seeded_and_enacted {

  /** (−) A ratified hard fork reaches the mempool's phase-2 major through the one-shot sink. */
  @Test
  void theOneShotSinkCarriesTheEnactedMajor() {
    Mempool mempool = new Mempool(new HashMap<>(), new ProtocolParams(0, 0), -1, 1 << 20);
    byte[] pv12 = Enact.applyHardFork(ConwayProtocolParams.pparams(), new ProtocolVersion(12, 0));
    List<byte[]> served = new ArrayList<>();

    FullNodeMain.oneShotEnactSink(null, mempool, (e, pp) -> {}, served::add).accept(5L, pv12);

    assertEquals(12, mempool.protocolMajor());
    assertEquals(1, served.size());
  }

  /** (+) A consumer throw before the served write leaves the served blob untouched. */
  @Test
  void theServedBlobIsCommittedLast() {
    Mempool mempool = new Mempool(new HashMap<>(), new ProtocolParams(0, 0), -1, 1 << 20);
    byte[] pv12 = Enact.applyHardFork(ConwayProtocolParams.pparams(), new ProtocolVersion(12, 0));
    List<byte[]> served = new ArrayList<>();
    var sink =
        FullNodeMain.oneShotEnactSink(
            null,
            mempool,
            (e, pp) -> {
              throw new IllegalStateException("reward stage failed");
            },
            served::add);

    assertThrows(IllegalStateException.class, () -> sink.accept(5L, pv12));
    assertTrue(served.isEmpty(), "N2C must not serve pparams the other consumers did not take");
  }

  /** (−) A from-genesis magic-164 mempool: genesis PV11, then 12 once the tip is Dijkstra. */
  @Test
  void aFromGenesisMagic164MempoolEndsOnPv12() throws Exception {
    ShelleyGenesis genesis =
        ShelleyGenesis.parse(
            java.nio.file.Files.readString(
                Path.of("src/test/resources/genesis/leios-164-shelley-genesis.json")));
    Mempool mempool = new Mempool(new HashMap<>(), new ProtocolParams(0, 0), -1, 1 << 20);
    boolean[] dijkstra = {false};
    mempool.setDijkstraTip(() -> dijkstra[0]);

    assertTrue(FullNodeMain.armFromGenesisMempool(mempool, new HashMap<>(), genesis, 0));
    assertEquals(11, mempool.protocolMajor(), "seeded from the genesis protocol version");

    dijkstra[0] = true; // the chain has crossed the ratified PV12 hard fork into Dijkstra
    assertEquals(12, mempool.protocolMajor(), "a Dijkstra tip is PV12, not the compiled PV11");
  }

  /** (−) The snapshot-boot seed: the served pparams' major, not the compiled-in default. */
  @Test
  void theBootSeedSetsTheMajor() {
    Mempool mempool = new Mempool(new HashMap<>(), new ProtocolParams(0, 0), -1, 1 << 20);
    FullNodeMain.seedMempoolProtocolMajor(mempool, 10);
    assertEquals(10, mempool.protocolMajor());
    FullNodeMain.seedMempoolProtocolMajor(mempool, 0); // unreadable: keep what is there
    assertEquals(10, mempool.protocolMajor());
  }
}
