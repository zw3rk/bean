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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Real-data verification of {@link SnapshotLoader#loadStakePoolParams}: decode the actual Preview
 * snapshot's {@code psStakePools} and confirm the navigation lands correctly — hundreds of
 * registered pools, most advertising sane relays. Data-gated: runs only when the snapshot {@code
 * state} file is given via {@code -Dcardano.bean.snapshot.state=<path>} (a soak/worktree artifact,
 * not in CI; the {@code cardano.bean.*} prefix is forwarded to the test JVM).
 */
final class StakePoolRelaysProbeTest {

  private static final Path STATE =
      Path.of(System.getProperty("cardano.bean.snapshot.state", "/nonexistent"));

  @Test
  void decodesRegisteredPoolRelaysFromTheRealSnapshot() throws Exception {
    Assumptions.assumeTrue(Files.exists(STATE), "snapshot state file not present: " + STATE);

    Map<String, List<Relay>> relays = SnapshotLoader.loadStakePoolParams(Files.readAllBytes(STATE));

    int pools = relays.size();
    long withRelays = relays.values().stream().filter(r -> !r.isEmpty()).count();
    long totalRelays = relays.values().stream().mapToLong(List::size).sum();
    long addrs =
        relays.values().stream()
            .flatMap(List::stream)
            .filter(r -> r instanceof Relay.Address)
            .count();
    long hosts =
        relays.values().stream().flatMap(List::stream).filter(r -> r instanceof Relay.Host).count();
    long srvs =
        relays.values().stream().flatMap(List::stream).filter(r -> r instanceof Relay.Srv).count();
    System.out.printf(
        "psStakePools: %d pools, %d with relays, %d relays total (%d addr, %d host, %d srv)%n",
        pools, withRelays, totalRelays, addrs, hosts, srvs);

    // A live Preview snapshot has hundreds of registered pools, the vast majority advertising at
    // least one relay — a sanity check that the navigation + per-pool decode landed correctly.
    assertTrue(pools > 50, "expected many registered pools, got " + pools);
    assertTrue(withRelays > pools / 2, "most pools should advertise a relay, got " + withRelays);
    assertTrue(totalRelays >= withRelays, "each relay-bearing pool contributes >=1 relay");
  }
}
