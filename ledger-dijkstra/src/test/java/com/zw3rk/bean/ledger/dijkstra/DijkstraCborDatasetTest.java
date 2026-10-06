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
package com.zw3rk.bean.ledger.dijkstra;

import com.zw3rk.bean.testkit.cbordataset.DatasetConfig;
import com.zw3rk.bean.testkit.cbordataset.EraCheck;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The Dijkstra CBOR dataset conformance run. Tagged {@code cbor-dataset}, so {@code gradle test}
 * never runs it; {@code make cbor-dataset-check} runs it through {@code
 * :ledger-dijkstra:cborDatasetTest} against the corpus fetched by {@code make cbor-dataset-fetch}.
 */
@Tag("cbor-dataset")
class DijkstraCborDatasetTest {

  @Test
  void dijkstraCorpusAgreesWithTheHaskellDecoderExactlyAsAcknowledged() {
    EraCheck.runAndVerify(
        DatasetConfig.fromSystemProperties(),
        "dijkstra",
        DijkstraCborDatasetMappings::rules,
        System.out::println);
  }
}
