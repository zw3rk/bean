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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.node.relay.RelayUpstreamClient;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.HashMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD106 wiring: the serve spec {@link RelayClientWiring} builds for a relay-egress link supplies
 * the live tip's era ({@link NodeFollower#cachedEraIndexSupplier}), not a fixed Conway. A
 * non-Conway tip is used so a revert to {@code CONWAY_ERA} (or to no supplier) is visible.
 */
final class Regression_zd106_relay_client_wiring_supplies_the_live_era {

  /** ns8 header {@code [5, h'']}: Babbage, an era the registry names but bean does not parse. */
  private static final byte[] BABBAGE_NS8_HEADER = {(byte) 0x82, 0x05, 0x40};

  private static RelayUpstreamClient.ServeSpec specOver(ChainDb chainDb) {
    return RelayClientWiring.egressServeSpec(
        "localhost",
        1,
        164L,
        new byte[32],
        null,
        new ChainDbChainReader(chainDb),
        new Mempool(new HashMap<>(), new ProtocolParams(0, 0), -1, 1 << 20),
        DiffusionObserver.NOOP,
        null,
        null,
        null,
        chainDb);
  }

  /** (-) The spec's era supplier follows the chain tip's era. */
  @Test
  void theEgressSpecTagsTxsWithTheTipEra(@TempDir Path dir) {
    ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
    byte[] hash = new byte[32];
    hash[0] = 1;
    immutable.append(0, 0, hash, BABBAGE_NS8_HEADER, new byte[] {(byte) 0x80});
    try (ChainDb chainDb = new ChainDb(immutable, 2160)) {
      assertTrue(chainDb.tip().isPresent(), "the Babbage block is the chain tip");
      assertEquals(
          NodeFollower.cachedEraIndexSupplier(chainDb).getAsInt(),
          specOver(chainDb).eraIndex().getAsInt());
      assertEquals(5, specOver(chainDb).eraIndex().getAsInt());
    }
  }

  /** (+) An empty chain defaults to Conway, as before. */
  @Test
  void anEmptyChainStillTagsConway(@TempDir Path dir) {
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      assertEquals(TxSubmission2.CONWAY_ERA, specOver(chainDb).eraIndex().getAsInt());
    }
  }
}
