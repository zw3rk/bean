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
package com.zw3rk.bean.node.perf;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import com.zw3rk.bean.node.ConsumerRegistry;
import org.junit.jupiter.api.Test;

/** AD68: {@code /peers} joins the tx-ingest idle age to dialled (mux-label keyed) peers too. */
final class PeersJsonTest {

  /** AD68 (+/regression): an {@code out host:port} ingest session shows on {@code outbound:host:port}. */
  @Test
  void ad68_dialledIngestSampleJoinsOutboundRow() {
    ConsumerRegistry consumers = new ConsumerRegistry();
    consumers.register("outbound:relay.example.com:3001");
    TxIngestActivity ingest = new TxIngestActivity(System::nanoTime);
    try (TxIngestActivity.Session s = ingest.open("out relay.example.com:3001")) {
      String json = PeersJson.render(consumers, null, ingest, null);
      assertTrue(json.contains("\"ingestIdleSeconds\":0"), json);
      assertFalse(json.contains("\"ingestIdleSeconds\":null"), json);
    }
  }

  /** AD68 (+): an accepted connection still joins on the full consumer id. */
  @Test
  void ad68_inboundStillJoinsOnFullId() {
    ConsumerRegistry consumers = new ConsumerRegistry();
    consumers.register("inbound:/20.0.0.11:51234");
    TxIngestActivity ingest = new TxIngestActivity(System::nanoTime);
    try (TxIngestActivity.Session s = ingest.open("inbound:/20.0.0.11:51234")) {
      String json = PeersJson.render(consumers, null, ingest, null);
      assertTrue(json.contains("\"ingestIdleSeconds\":0"), json);
    }
  }

  /** AD68 (-): a different dialled endpoint's session does not leak onto this row. */
  @Test
  void ad68_otherEndpointDoesNotJoin() {
    ConsumerRegistry consumers = new ConsumerRegistry();
    consumers.register("outbound:relay.example.com:3001");
    TxIngestActivity ingest = new TxIngestActivity(System::nanoTime);
    try (TxIngestActivity.Session s = ingest.open("out relay.example.com:3002")) {
      String json = PeersJson.render(consumers, null, ingest, null);
      assertTrue(json.contains("\"ingestIdleSeconds\":null"), json);
    }
  }
}
