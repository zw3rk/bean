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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.Point;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * AD28: a TRUST resume's {@code installPulserSidecar} restored {@code currentDRepActivity} from the
 * freeze's pparams but not {@code currentGovActionLifetime}, so proposal expiries stayed on the
 * snapshot-boot value for the whole resumed epoch. (+) a freeze whose govActionLifetime equals the
 * boot value leaves it unchanged; (-) a freeze carrying an enacted change installs it.
 */
final class Regression_ad28_sidecar_install_restores_gov_action_lifetime {

  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);

  /** The baseline's govActionLifetime (read, not assumed). */
  private static final byte[] BASE_PP = ConwayProtocolParams.pparams();

  private static RatifyMonitor monitor() {
    return RatifyMonitor.pointAware(
        EPOCHS,
        2,
        GovRelation.ROOT,
        () -> GovState.EMPTY,
        () -> VoteDelegationState.EMPTY,
        c -> 0L,
        Map::of,
        () -> BASE_PP,
        epoch -> emptyInputs(),
        (epoch, pp) -> {});
  }

  @Test
  void ad28FreezeWithChangedLifetimeInstallsIt() {
    RatifyMonitor m = monitor();
    byte[] changed = withLifetime(77);
    assertTrue(install(m, changed));
    assertEquals(77L, m.currentGovActionLifetime(), "AD28: the freeze's enacted lifetime");
  }

  @Test
  void ad28FreezeWithUnchangedLifetimeKeepsTheBaselineValue() {
    RatifyMonitor m = monitor();
    assertTrue(install(m, BASE_PP));
    assertEquals(
        com.zw3rk.bean.ledger.conway.SnapshotLoader.loadGovActionLifetime(BASE_PP),
        m.currentGovActionLifetime());
  }

  private static boolean install(RatifyMonitor m, byte[] pp) {
    byte[] payload =
        PulserFreezeSidecarCodec.encode(5, GovState.EMPTY, emptyInputs(), pp, GovRelation.ROOT);
    return m.installPulserSidecar(Point.at(500, new byte[32]), payload);
  }

  /** The baseline with govActionLifetime (ParameterChange key 29) set to {@code lifetime}. */
  private static byte[] withLifetime(long lifetime) {
    byte[] update =
        new CborWriter().writeMapHeader(1).writeUInt(29).writeUInt(lifetime).toByteArray();
    return Enact.applyParameterChange(BASE_PP, update);
  }

  private static Inputs emptyInputs() {
    return new Inputs(
        new DRepStakeDistribution(Map.of()),
        cred -> false,
        List.of(),
        0L,
        new CommitteeState(List.of(), Ratio.ZERO, false, false),
        id -> 0L,
        0L);
  }
}
