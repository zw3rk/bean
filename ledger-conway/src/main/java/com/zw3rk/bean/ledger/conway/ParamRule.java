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

/**
 * The parameter-dependent admission rules B4 counts. G is the parameter set the from-genesis
 * mempool runs on; B1 is the from-genesis parameter state. See {@link ParamRuleProbe}.
 */
public enum ParamRule {
  /** An output (or the collateral return) below its minimum coin; {@code coinsPerUtxoByte}. */
  MIN_UTXO("min_utxo"),
  /** An output value larger than {@code maxValSize}. */
  VALUE_SIZE("value_size"),
  /** Fee below the size fee ({@code minFeeA * size + minFeeB}). A control: G and B1 agree. */
  MIN_FEE_SIZE("min_fee_size"),
  /** Fee covers the size fee but not the size fee plus the script fee (prices * ExUnits). */
  MIN_FEE_SCRIPT("min_fee_script"),
  /** Fee covers size plus script fee but not the full minimum with the reference-script tier. */
  MIN_FEE_REFSCRIPT("min_fee_refscript"),
  /** Declared ExUnits above {@code maxTxExUnits}. */
  EX_UNITS_TX("ex_units_tx"),
  /** Collateral below {@code collateralPercentage} of the fee, or a bad collateral balance. */
  COLLATERAL_PERCENT("collateral_percent"),
  /** More collateral inputs than {@code maxCollateralInputs}. */
  COLLATERAL_INPUTS("collateral_inputs"),
  /** {@code script_data_hash} differs from the one the cost models give. */
  SCRIPT_INTEGRITY("script_integrity"),
  /** A proposal whose declared deposit differs from {@code govActionDeposit}. */
  GOV_PROPOSAL_DEPOSIT("gov_proposal_deposit"),
  /** A DRep (or stake) registration whose declared deposit differs from the parameter. */
  DREP_DEPOSIT("drep_deposit"),
  /** Ada does not balance once proposal and DRep deposits are priced from the parameters. */
  DEPOSIT_CONSERVATION("deposit_conservation"),
  /** Transaction larger than {@code maxTxSize}. A control. */
  MAX_TX_SIZE("max_tx_size"),
  /** Reference scripts above the per-transaction cap. A control. */
  REF_SCRIPT_CAP("ref_script_cap");

  private final String label;

  ParamRule(String label) {
    this.label = label;
  }

  /** The metric label. */
  public String label() {
    return label;
  }
}
