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
package com.zw3rk.bean.ledger.conway.ndc;

import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.ForecastHorizon;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongUnaryOperator;
import java.util.regex.Pattern;

/**
 * Turns a pragma ledger-rules fixture into bean's ledger inputs. Stage 1 covers the protocol
 * parameters, the era history (slot to epoch, forecast horizon, slot time) and the network id; the
 * initial ledger state is added in stage 2.
 *
 * <p>Nothing here adds a rule. Where the fixture asks for something bean cannot represent, the
 * builder throws {@link UnsupportedFixture} rather than approximating it.
 */
public final class FixtureStateBuilder {

  /** The fixture needs something bean's ledger inputs cannot represent. */
  public static final class UnsupportedFixture extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public UnsupportedFixture(String id, String reason) {
      super("fixture " + id + " unsupported: " + reason);
    }
  }

  /**
   * What the builder produced so far.
   *
   * @param pparams the protocol parameters
   * @param protocolMajor the enacted protocol major version ({@code version.major})
   * @param networkId 0 for every test network, 1 for mainnet
   * @param epochOfSlot slot to epoch from the fixture's era history
   * @param horizon the forecast horizon for the fixture's point
   * @param slotTime system start 0, 1 s slots, bound to {@code horizon}
   */
  public record Built(
      ProtocolParams pparams,
      int protocolMajor,
      int networkId,
      LongUnaryOperator epochOfSlot,
      ForecastHorizon horizon,
      SlotTime slotTime) {}

  /**
   * Parameter keys bean's rules do not read. The shared preset supplies the network's value and
   * that is harmless; a fixture {@code $override} of one of these would change a rule bean does not
   * have, so it is refused instead of ignored.
   */
  static final Set<String> NOT_REPRESENTABLE =
      Set.of(
          "min_stake_pool_cost",
          "max_block_header_size",
          "stake_pool_pledge_influence",
          "desired_number_of_stake_pools",
          "monetary_expansion",
          "treasury_expansion",
          "stake_pool_voting_thresholds",
          "delegate_representative_voting_thresholds",
          "constitutional_committee_min_size",
          "constitutional_committee_max_term_length",
          "governance_action_lifetime",
          "delegate_representative_max_idle_time",
          "min_utxo_deposit_constant");

  private static final Pattern TESTNET = Pattern.compile("preprod|preview|testnet_[0-9]+");

  private FixtureStateBuilder() {}

  /** Build the stage-1 inputs of {@code fx}; each fixture gets its own, nothing is shared. */
  public static Built build(LedgerFixture fx) {
    ProtocolParams pp = protocolParams(fx);
    LedgerFixture.Era era = conwayEra(fx);
    LongUnaryOperator epochOfSlot = fx.eraHistory()::epochOfSlot;
    long slot = fx.point().slot();
    if (slot < era.start().slot()) {
      throw new UnsupportedFixture(fx.id(), "point slot " + slot + " is before the era start");
    }
    ForecastHorizon horizon = ForecastHorizon.ofEndSlot(fx.eraHistory().horizonEndSlot(slot));
    // System start 0 and a first Shelley slot of 0, as the reference harness builds its SlotConfig.
    SlotTime slotTime = SlotTime.of(0L, 0L, horizon);
    return new Built(
        pp,
        Math.toIntExact(fx.params().version().major()),
        networkId(fx.id(), fx.network()),
        epochOfSlot,
        horizon,
        slotTime);
  }

  /** 0 for preprod, preview and {@code testnet_<n>}; 1 for mainnet. */
  public static int networkId(String id, String network) {
    if (network.equals("mainnet")) {
      return 1;
    }
    if (TESTNET.matcher(network).matches()) {
      return 0;
    }
    throw new UnsupportedFixture(id, "unknown network " + network);
  }

  /**
   * The only era bean can run against: exactly one open Conway era with 1 s slots. Any other
   * history would need a hard-fork combinator bean's rule adapter does not model.
   */
  static LedgerFixture.Era conwayEra(LedgerFixture fx) {
    List<LedgerFixture.Era> eras = fx.eraHistory().eras();
    if (eras.size() != 1) {
      throw new UnsupportedFixture(fx.id(), "era history has " + eras.size() + " eras, expected 1");
    }
    LedgerFixture.Era e = eras.get(0);
    if (!e.eraName().equals("Conway")) {
      throw new UnsupportedFixture(fx.id(), "era is " + e.eraName() + ", expected Conway");
    }
    if (e.slotLengthMs() != 1000) {
      throw new UnsupportedFixture(
          fx.id(), "slot length " + e.slotLengthMs() + " ms, expected 1000");
    }
    if (e.end() != null) {
      throw new UnsupportedFixture(fx.id(), "the Conway era is not open-ended");
    }
    return e;
  }

  /**
   * The fixture's protocol parameters as bean's {@link ProtocolParams}, built with the public
   * constructor (the same constructor the snapshot decoder ends in).
   *
   * <p>Reference-script pricing is bean's own tier: {@link ProtocolParams#REF_SCRIPT_COST_STRIDE}
   * bytes per step and {@link ProtocolParams#REF_SCRIPT_COST_MULTIPLIER} between steps, with the
   * fixture's {@code base} as the per-byte price. A fixture with another range or multiplier is
   * refused. {@code max_reference_scripts_size} must be the cap bean applies (204800); it is passed
   * as unset so that constant binds.
   */
  static ProtocolParams protocolParams(LedgerFixture fx) {
    String id = fx.id();
    LedgerFixture.Params p = fx.params();
    for (String k : fx.paramOverrides()) {
      if (NOT_REPRESENTABLE.contains(k)) {
        throw new UnsupportedFixture(id, "$override of " + k + ", which bean's rules do not read");
      }
    }
    LedgerFixture.MinFeeRefScripts ref = p.minFeeReferenceScripts();
    if (ref.range() != ProtocolParams.REF_SCRIPT_COST_STRIDE) {
      throw new UnsupportedFixture(
          id, "min_fee_reference_scripts.range " + ref.range() + " != bean's fixed 25600");
    }
    if (!ratio(ref.multiplier()).equals(ProtocolParams.REF_SCRIPT_COST_MULTIPLIER)) {
      throw new UnsupportedFixture(
          id, "min_fee_reference_scripts.multiplier " + ref.multiplier() + " != bean's fixed 6/5");
    }
    if (p.maxReferenceScriptsSize() != 204_800L) {
      throw new UnsupportedFixture(
          id,
          "max_reference_scripts_size "
              + p.maxReferenceScriptsSize()
              + " != the 204800 cap bean applies");
    }
    Map<Integer, long[]> models = new LinkedHashMap<>();
    LedgerFixture.PlutusCostModels m = p.plutusCostModels();
    if (m.v1() != null) {
      models.put(CostModels.PLUTUS_V1, m.v1());
    }
    if (m.v2() != null) {
      models.put(CostModels.PLUTUS_V2, m.v2());
    }
    if (m.v3() != null) {
      models.put(CostModels.PLUTUS_V3, m.v3());
    }
    return new ProtocolParams(
        p.minFeeCoefficient(),
        p.minFeeConstant(),
        p.stakeCredentialDeposit(),
        p.stakePoolDeposit(),
        p.maxTransactionSize(),
        p.minUtxoDepositCoefficient(),
        ratio(ref.base()),
        p.collateralPercentage(),
        p.maxValueSize(),
        p.maxCollateralInputs(),
        p.maxExecutionUnitsPerTransaction().mem(),
        p.maxExecutionUnitsPerTransaction().steps(),
        p.governanceActionDeposit(),
        new CostModels(models),
        ratio(p.scriptExecutionPrices().memPrice()),
        ratio(p.scriptExecutionPrices().stepPrice()),
        p.maxBlockBodySize(),
        p.maxExecutionUnitsPerBlock().mem(),
        p.maxExecutionUnitsPerBlock().steps(),
        p.delegateRepresentativeDeposit(),
        p.stakePoolRetirementEpochBound(),
        ProtocolParams.MAX_REF_SCRIPT_SIZE_PER_TX_UNSET);
  }

  private static Ratio ratio(LedgerFixture.Ratio r) {
    return Ratio.of(r.numerator(), r.denominator());
  }
}
