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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The evolving scalar protocol-parameter state for the self-contained from-genesis served-pparams
 * derivation (#47, the P-series): seed from the Shelley genesis (P1), apply the pre-Conway
 * pparam-update mechanism (P2), extend with each era hard fork's new scalars (P3), then the Conway
 * recurring enactment threads it forward. Scalars are keyed by their {@code cardano-cli} name (the
 * same keys the published ledger scalar decoder and oracle JSON use), so the derived state diffs
 * directly against a node oracle.
 *
 * <p>Immutable value type — every mutation returns a new state. Tracks only the scalar gov-relevant
 * params + the protocol version (the cert's compared surface); the non-scalar fields (cost models,
 * prices, voting thresholds) are layered into the Conway-array serialization in P3.
 *
 * @param scalars the scalar protocol params present so far, by cardano-cli key
 * @param protocolMajor the major protocol version
 * @param protocolMinor the minor protocol version
 *
 * <p><b>QUARANTINE — off the production path (Bean Hardening Plan T11, finding F3).</b> Nothing
 * reachable from {@code FullNodeMain} calls this class; it is driven by {@link GenesisStakingReplay} / {@link PParamsSerializer}, driven only by {@code main()} drivers. Its output is
 * seed parameters for those drivers — a <b>harness result, not consensus evidence</b>: the node never consults it to
 * accept, reject, forge or serve anything, and a divergence here cannot by itself corrupt node
 * state.
 *
 * <p>Keep it that way. This package is a <em>second</em> implementation of ledger semantics that
 * has to track Conway/Dijkstra rule changes by hand, in the module with no ledger test depth, so
 * wiring it into a follow or resume path puts a shadow ledger on the consensus path — the exact
 * hazard F3 names. If a production path needs this rule, take it from {@code ledger-conway} (or
 * {@code ledger-dijkstra}) instead of reaching in here.
 */
public record PParamsState(Map<String, Long> scalars, long protocolMajor, long protocolMinor) {

  public PParamsState {
    scalars = Map.copyOf(scalars);
  }

  /** Seed the scalar state from the Shelley genesis (the staking eras' starting protocol params). */
  public static PParamsState fromShelley(ShelleyGenesis genesis) {
    return new PParamsState(
        genesis.pparamScalars(), genesis.protocolMajor(), genesis.protocolMinor());
  }

  /** This scalar's current value, if present. */
  public Optional<Long> scalar(String key) {
    return Optional.ofNullable(scalars.get(key));
  }

  /**
   * Apply a scalar delta — the pre-Conway update or a hard-fork's new defaults — returning a new
   * state. Keys present in {@code delta} are set/overwritten; absent keys are untouched.
   */
  public PParamsState withScalars(Map<String, Long> delta) {
    if (delta.isEmpty()) {
      return this;
    }
    Map<String, Long> merged = new LinkedHashMap<>(scalars);
    merged.putAll(delta);
    return new PParamsState(merged, protocolMajor, protocolMinor);
  }

  /** Set the protocol version (a hard fork's version bump), returning a new state. */
  public PParamsState withProtocolVersion(long major, long minor) {
    return new PParamsState(scalars, major, minor);
  }
}
