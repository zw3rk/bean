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
package com.zw3rk.bean.sentry.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Pins provider-backed outbound as the only production construction and deployment path. */
final class SentryAgentProviderOutboundBoundaryTest {

  @Test
  void agentConstructsOnlyTheProviderBackedOutbound() throws IOException {
    Path repository = repositoryRoot();
    String agent =
        Files.readString(
            repository.resolve(
                "sentry-agent/src/main/java/com/zw3rk/bean/sentry/agent/SentryAgent.java"));
    List<String> forbidden =
        List.of(
            "SentryFollower",
            "PeerPool",
            "SentryConnector",
            "activeFollowers",
            "governorLoop",
            "config.outboundPeerselection()");
    List<String> violations = new ArrayList<>();
    for (String legacy : forbidden) {
      if (agent.contains(legacy)) {
        violations.add(legacy);
      }
    }
    assertTrue(
        violations.isEmpty(),
        () -> "legacy outbound remains reachable in SentryAgent: " + violations);
    assertEquals(
        1,
        occurrences(agent, "new PeerSelectionOutbound("),
        "each network must have exactly one unconditional provider-backed construction site");
  }

  @Test
  void deploymentNoLongerCarriesTheRetiredFeatureFlag() throws IOException {
    Path repository = repositoryRoot();
    for (String file : List.of("cloud/sentry-fly/entrypoint.sh", "cloud/sentry-fly/fly.toml")) {
      assertFalse(
          Files.readString(repository.resolve(file)).contains("SENTRY_OUTBOUND_PEERSELECTION"),
          () -> file + " must not gate the retained provider-backed path");
    }
  }

  private static int occurrences(String text, String needle) {
    int count = 0;
    int offset = 0;
    while ((offset = text.indexOf(needle, offset)) >= 0) {
      count++;
      offset += needle.length();
    }
    return count;
  }

  private static Path repositoryRoot() {
    Path current = Path.of("").toAbsolutePath();
    while (current != null && !Files.isDirectory(current.resolve("sentry-agent"))) {
      current = current.getParent();
    }
    if (current == null) {
      throw new IllegalStateException("cannot locate repository root");
    }
    return current;
  }
}
