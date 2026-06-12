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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Real-data verification of the snapshot gov-state decoder (increment 6 step 4): decode the actual
 * PreProd e293 snapshot's {@code ConwayGovState} and cross-check against the stock {@code
 * cardano-cli query gov-state} ground truth (14 committee members, threshold 2/3, the van Rossem
 * HardForkInitiation to PV11 among the tabled proposals). Skips unless {@code /tmp/e293-state} (the
 * snapshot's {@code state} file, copied from the soak host) is present — this is a data-gated
 * verification, not a hermetic unit test.
 */
final class GovStateProbeTest {

  private static final Path STATE = Path.of("/tmp/e293-state");

  @Test
  void decodesRealSnapshotGovStateMatchingOracle() throws Exception {
    Assumptions.assumeTrue(
        Files.isRegularFile(STATE), "no /tmp/e293-state — skipping real-data probe");
    byte[] state = Files.readAllBytes(STATE);

    SnapshotGovState gov = SnapshotGovStateLoader.decode(SnapshotLoader.rawConwayGovState(state));

    // Committee: 14 members, threshold 2/3 (matches `cardano-cli query gov-state`).
    assertEquals(14, gov.committeeMembers().size(), "committee member count");
    assertEquals(0, gov.committeeThreshold().compareTo(Ratio.of(2, 3)), "committee threshold");
    // Members are script credentials (the oracle shows scriptHash-… cold creds).
    assertTrue(
        gov.committeeMembers().keySet().stream().allMatch(Credential::isScript),
        "committee members are script credentials");

    // Proposals: the e293 snapshot tables exactly the two pre-fork proposals, and one is the van
    // Rossem HardForkInitiation to protocol version 11 (the action that enacted at 293→294).
    assertEquals(2, gov.govState().tabledCount(), "tabled proposal count");
    boolean hasVanRossemHardFork =
        gov.govState().tabledProposals().values().stream()
            .map(p -> p.action())
            .anyMatch(
                a ->
                    a instanceof GovAction.HardForkInitiation hf
                        && hf.protocolVersion().major() == 11);
    assertTrue(hasVanRossemHardFork, "the e293 snapshot tables the van Rossem HardForkInitiation");

    // Every tabled proposal carries its expiry epoch + accumulated votes, decoded without error.
    gov.govState()
        .tabledProposals()
        .keySet()
        .forEach(id -> assertTrue(gov.expiresAfter().containsKey(id), "expiry for every proposal"));
    assertEquals(4, gov.roots().size(), "GovRelation has 4 per-purpose roots");
  }
}
