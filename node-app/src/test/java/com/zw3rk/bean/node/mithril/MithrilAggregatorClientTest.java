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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.mithril.MithrilCertificate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/**
 * {@link MithrilAggregatorClient}. The pure {@code preferredUri} location-selection is unit-tested;
 * the HTTP path is exercised by an opt-in live test against the real preview aggregator.
 */
final class MithrilAggregatorClientTest {

  @Test
  void prefersCloudStorageThenFallsBackToAggregator() {
    List<?> locations =
        List.of(
            Map.of("type", "aggregator", "uri", "https://agg/route"),
            Map.of("type", "cloud_storage", "uri", "https://cdn/object.tar.zst"));
    assertEquals("https://cdn/object.tar.zst", MithrilAggregatorClient.preferredUri(locations));
  }

  @Test
  void fallsBackWhenNoCloudStorage() {
    List<?> locations = List.of(Map.of("type", "aggregator", "uri", "https://agg/route"));
    assertEquals("https://agg/route", MithrilAggregatorClient.preferredUri(locations));
  }

  @Test
  void nullWhenNoUsableLocation() {
    assertNull(MithrilAggregatorClient.preferredUri(List.of()));
    assertNull(MithrilAggregatorClient.preferredUri(null));
    assertNull(MithrilAggregatorClient.preferredUri(List.of(Map.of("type", "x"))));
  }

  @Test
  @EnabledIfSystemProperty(named = "bean.mithril.live", matches = "true")
  void liveResolvesPreviewArtifactAndTipCertificate() throws Exception {
    var client =
        new MithrilAggregatorClient(
            "https://aggregator.pre-release-preview.api.mithril.network/aggregator");
    Map<String, Object> artifact = client.latestCardanoDatabaseArtifact();
    assertNotNull(artifact.get("certificate_hash"));
    assertNotNull(artifact.get("merkle_root"));
    assertNotNull(
        MithrilAggregatorClient.preferredUri(
            (List<?>) ((Map<?, ?>) artifact.get("ancillary")).get("locations")));
    MithrilCertificate tip = client.certificate((String) artifact.get("certificate_hash"));
    assertTrue(tip.aggregateVerificationKeyHex().length() > 0, "tip cert parses");
  }
}
