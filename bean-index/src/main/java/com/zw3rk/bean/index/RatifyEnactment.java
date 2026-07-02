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
package com.zw3rk.bean.index;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;

/**
 * The per-epoch-boundary Conway RATIFY/ENACT source (task&nbsp;#71) installed on a {@link
 * LedgerAccountingProjection} via {@link LedgerAccountingProjection#withRatifyEnactment} — the
 * index-side counterpart of {@code node-app}'s {@code RatifyMonitor}. At each boundary the
 * projection runs {@link GovernanceEnactment#enactForEpoch} over its retained raw pparams array
 * using these members:
 *
 * <ul>
 *   <li>{@link #govState} — the tabled proposals + votes (the projection's gov source, e.g. {@code
 *       LedgerProjection.governance()});
 *   <li>{@link #initialRelation} — the enacted-action chain the projection starts from ({@link
 *       GovRelation#ROOT} from genesis; the snapshot's {@code prevGovActionIds} when seeded);
 *   <li>{@link #inputsFor} — the per-epoch {@link GovernanceEnactment.Inputs} (built at wiring time
 *       via {@link BeanRatifyInputs#assemble} from the same folded state — see {@link
 *       #fromIndexState});
 *   <li>{@link #enforce} — the monitor→enforce gate. <b>Default MONITOR-ONLY</b> (compute + log the
 *       candidate, leave the served pparams byte-exact); {@code true} only under {@code
 *       -Dcardano.bean.ratify.enact=true} (see {@link #enforceFromSystemProperty()}), the same
 *       fail-closed discipline as the node — enacting a wrong pparams value is only safe once the
 *       recurring computation is soak-verified against a node oracle.
 * </ul>
 */
public record RatifyEnactment(
    Supplier<GovState> govState,
    GovRelation initialRelation,
    LongFunction<GovernanceEnactment.Inputs> inputsFor,
    boolean enforce) {

  public RatifyEnactment {
    Objects.requireNonNull(govState, "govState");
    Objects.requireNonNull(initialRelation, "initialRelation");
    Objects.requireNonNull(inputsFor, "inputsFor");
  }

  /**
   * Whether the operator has flipped recurring enactment on ({@code
   * -Dcardano.bean.ratify.enact=true}). Production wiring passes this as {@link #enforce}; tests
   * pass an explicit boolean (no global mutable state), mirroring how {@code FullNodeMain} reads
   * the flag and supplies a real-vs-no-op enact consumer to {@code RatifyMonitor}.
   */
  public static boolean enforceFromSystemProperty() {
    return Boolean.getBoolean("cardano.bean.ratify.enact");
  }

  /**
   * Assemble a {@link RatifyEnactment} from bean-index's folded state: the {@code govState} source
   * + the per-epoch {@link GovernanceEnactment.Inputs} built by {@link BeanRatifyInputs#assemble}
   * from {@code govTracker}'s vote-delegation graph and {@code accounting}'s {@code set}-snapshot
   * stake + pool distribution, with the caller's best-effort DRep registry / expiry / committee /
   * per-action expiry. This is the production wiring seam; {@code accounting} is the projection the
   * enactment is installed on.
   */
  public static RatifyEnactment fromIndexState(
      Supplier<GovState> govState,
      GovRelation initialRelation,
      GovernanceStateTracker govTracker,
      LedgerAccountingProjection accounting,
      Set<Credential> registeredDReps,
      Predicate<Credential> dRepExpired,
      CommitteeState committee,
      ToLongFunction<GovActionId> expiresAfter,
      boolean enforce) {
    LongFunction<GovernanceEnactment.Inputs> inputsFor =
        epoch ->
            BeanRatifyInputs.assemble(
                govTracker, accounting, registeredDReps, dRepExpired, committee, expiresAfter);
    return new RatifyEnactment(govState, initialRelation, inputsFor, enforce);
  }
}
