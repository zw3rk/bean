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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSource;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSources;
import com.zw3rk.bean.node.NetworkTarget;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Which peers the EB closure fetch is allowed to dial. This runs ON THE FOLD PATH, so a malformed
 * operator string must degrade to "one fewer source", never to an exception that reaches the sink.
 */
final class LeiosClosureSourceResolverTest {

  private static final NetworkTarget TARGET =
      new NetworkTarget("leios-node.play.dev.cardano.org", 3001, 164);

  private static List<String> hosts(LeiosClosureSources sources) {
    return sources.all().stream().map(LeiosClosureSource::toString).toList();
  }

  @Test
  @DisplayName("(-) no peers, no property: the pre-fix single source")
  void bareTargetIsTheOnlySource() {
    LeiosClosureSources s = LeiosClosureSourceResolver.resolve(TARGET, List.of(), null);
    assertEquals(List.of("leios-node.play.dev.cardano.org:3001:164"), hosts(s));
  }

  @Test
  @DisplayName("(+) --peers roots join as closure sources, at the target's magic")
  void peerRootsBecomeSources() {
    LeiosClosureSources s =
        LeiosClosureSourceResolver.resolve(TARGET, List.of("relay-a.example:3001"), null);
    assertEquals(
        List.of("leios-node.play.dev.cardano.org:3001:164", "relay-a.example:3001:164"), hosts(s));
  }

  @Test
  @DisplayName("(+) the darwin-2 case: --peers repeats --target, so it collapses to one")
  void peerRootEqualToTargetCollapses() {
    LeiosClosureSources s =
        LeiosClosureSourceResolver.resolve(
            TARGET, List.of("leios-node.play.dev.cardano.org:3001"), null);
    assertEquals(1, s.size(), "the same endpoint must not be dialed twice");
  }

  @Test
  @DisplayName("(+) THE OPERATOR LEVER: -Dcardano.bean.leios.closure.peers adds real redundancy")
  void propertyAddsExplicitSources() {
    LeiosClosureSources s =
        LeiosClosureSourceResolver.resolve(
            TARGET,
            List.of("leios-node.play.dev.cardano.org:3001"),
            "149.248.207.219:3003, relay-b.example:3001");
    assertEquals(
        List.of(
            "leios-node.play.dev.cardano.org:3001:164",
            "149.248.207.219:3003:164",
            "relay-b.example:3001:164"),
        hosts(s));
  }

  @Test
  @DisplayName("(+) an explicit magic is honoured (host:port:magic)")
  void explicitMagicIsHonoured() {
    LeiosClosureSources s =
        LeiosClosureSourceResolver.resolve(TARGET, List.of(), "relay-c.example:3001:42");
    assertEquals(
        List.of("leios-node.play.dev.cardano.org:3001:164", "relay-c.example:3001:42"), hosts(s));
  }

  @Test
  @DisplayName("(-) malformed entries are skipped, never thrown — this is the fold path")
  void malformedEntriesAreSkippedNotThrown() {
    LeiosClosureSources s =
        assertDoesNotThrow(
            () ->
                LeiosClosureSourceResolver.resolve(
                    TARGET,
                    List.of("", "   ", "no-port", "host:notanumber"),
                    "also-bad, :3001, host:99999999, good.example:3001"));
    assertEquals(
        List.of("leios-node.play.dev.cardano.org:3001:164", "good.example:3001:164"), hosts(s));
  }

  @Test
  @DisplayName("(-) null peer list and null property are both safe")
  void nullsAreSafe() {
    assertEquals(1, LeiosClosureSourceResolver.resolve(TARGET, null, null).size());
    assertEquals(1, LeiosClosureSourceResolver.resolve(TARGET, null, "  ").size());
  }
}
