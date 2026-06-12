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

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.util.EnumSet;
import java.util.Set;

/**
 * Classifies the protocol-parameter <b>groups</b> a {@code protocol_param_update} touches — the
 * input to a {@code ParameterChange} governance action's threshold selection. Part of increment 4d
 * of the live-pparams enactment milestone ({@code
 * lode/plan/conway-governance-pparam-enactment.md}).
 *
 * <p>Grounded in the upstream Conway CDDL keys ({@code protocol_param_update}, keys 0–33; there is
 * <em>no</em> {@code protocol_version} key — Conway protocol-version changes go only through {@code
 * HardForkInitiation}) and the {@code ConwayPParams} {@code THKD '(PPGroups drepGroup poolGroup)}
 * tags (cardano-ledger {@code Conway/PParams.hs}). Each parameter belongs to exactly one <b>DRep
 * group</b> (Network / Economic / Technical / Governance) and is either in the <b>Security
 * group</b> (SPOs vote on it) or not.
 *
 * <ul>
 *   <li>DReps vote on a {@code ParameterChange} with the <em>maximum</em> threshold over the DRep
 *       groups touched ({@code pparamsUpdateThreshold}).
 *   <li>SPOs vote on a {@code ParameterChange} only if it touches at least one Security-group
 *       parameter ({@code pvtPPSecurityGroup}); otherwise SPOs do not vote on it.
 * </ul>
 */
public final class PParamGroups {

  private PParamGroups() {}

  /** A protocol parameter's DRep voting group. */
  public enum DRepGroup {
    NETWORK,
    ECONOMIC,
    TECHNICAL,
    GOVERNANCE
  }

  /** The groups a {@code protocol_param_update} touches. */
  public record Modified(Set<DRepGroup> dRepGroups, boolean touchesSecurity) {}

  // The DRep group of each protocol_param_update key (indexed by key; null = unused key). Conway
  // keys 0–33, gaps at 12–15. Mirrors the ConwayPParams THKD drep-group tags.
  private static final DRepGroup[] DREP_GROUP = new DRepGroup[34];

  // Whether each key is in the Security group (SPOs vote). Mirrors the THKD pool-group tags.
  private static final boolean[] SECURITY = new boolean[34];

  static {
    put(0, DRepGroup.ECONOMIC, true); // minfee A (txFeePerByte)
    put(1, DRepGroup.ECONOMIC, true); // minfee B (txFeeFixed)
    put(2, DRepGroup.NETWORK, true); // max block body size
    put(3, DRepGroup.NETWORK, true); // max tx size
    put(4, DRepGroup.NETWORK, true); // max block header size
    put(5, DRepGroup.ECONOMIC, false); // key deposit
    put(6, DRepGroup.ECONOMIC, false); // pool deposit
    put(7, DRepGroup.TECHNICAL, false); // maximum epoch (eMax)
    put(8, DRepGroup.TECHNICAL, false); // n_opt
    put(9, DRepGroup.TECHNICAL, false); // pool pledge influence (a0)
    put(10, DRepGroup.ECONOMIC, false); // expansion rate (rho)
    put(11, DRepGroup.ECONOMIC, false); // treasury growth rate (tau)
    put(16, DRepGroup.ECONOMIC, false); // min pool cost
    put(17, DRepGroup.ECONOMIC, true); // ada per utxo byte (coinsPerUTxOByte)
    put(18, DRepGroup.TECHNICAL, false); // cost models
    put(19, DRepGroup.ECONOMIC, false); // execution prices
    put(20, DRepGroup.NETWORK, false); // max tx ex units
    put(21, DRepGroup.NETWORK, true); // max block ex units
    put(22, DRepGroup.NETWORK, true); // max value size
    put(23, DRepGroup.TECHNICAL, false); // collateral percentage
    put(24, DRepGroup.NETWORK, false); // max collateral inputs
    put(25, DRepGroup.GOVERNANCE, false); // pool voting thresholds
    put(26, DRepGroup.GOVERNANCE, false); // drep voting thresholds
    put(27, DRepGroup.GOVERNANCE, false); // committee min size
    put(28, DRepGroup.GOVERNANCE, false); // committee max term length
    put(29, DRepGroup.GOVERNANCE, false); // governance action lifetime
    put(30, DRepGroup.GOVERNANCE, true); // governance action deposit
    put(31, DRepGroup.GOVERNANCE, false); // drep deposit
    put(32, DRepGroup.GOVERNANCE, false); // drep activity
    put(33, DRepGroup.ECONOMIC, true); // min fee ref-script cost per byte
  }

  private static void put(int key, DRepGroup group, boolean security) {
    DREP_GROUP[key] = group;
    SECURITY[key] = security;
  }

  /**
   * Classify the groups touched by a raw {@code protocol_param_update} map. Unknown keys (outside
   * the deployed Conway set) contribute no group — a future parameter would require this table to
   * be extended.
   */
  public static Modified modifiedGroups(byte[] rawProtocolParamUpdate) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawProtocolParamUpdate));
    EnumSet<DRepGroup> groups = EnumSet.noneOf(DRepGroup.class);
    boolean security = false;
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      long key = r.readUInt();
      r.skipValue(); // the parameter value is irrelevant to its group
      if (key >= 0 && key < DREP_GROUP.length && DREP_GROUP[(int) key] != null) {
        groups.add(DREP_GROUP[(int) key]);
        security |= SECURITY[(int) key];
      }
    }
    return new Modified(groups, security);
  }
}
