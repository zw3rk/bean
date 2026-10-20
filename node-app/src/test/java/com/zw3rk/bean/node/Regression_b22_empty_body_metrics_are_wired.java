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

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * NDC-B22: the counters only help an operator if the producer boot registers them on {@code
 * /metrics}. The registration is a source-level invariant here because starting a producer needs
 * keys and a node.
 */
final class Regression_b22_empty_body_metrics_are_wired {

  @Test
  void theProducerBootRegistersTheEmptyBodySectionOnTheSharedMetrics() throws IOException {
    Path wiring = Path.of("src/main/java/com/zw3rk/bean/node/ProducerWiring.java");
    assertTrue(
        Files.isRegularFile(wiring), "runs in the node-app module: " + wiring.toAbsolutePath());
    String source = Files.readString(wiring).replaceAll("\\s+", "");
    assertTrue(
        source.contains(
            "ForgeEmptyBodyStatus.register(com.zw3rk.bean.node.perf.MetricsSections.shared(),"
                + "mempool)"),
        "startBlockProducer registers the NDC-B22 counters on MetricsSections.shared()");
  }
}
