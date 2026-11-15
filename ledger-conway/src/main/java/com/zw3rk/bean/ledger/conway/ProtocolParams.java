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

import java.math.BigInteger;

/**
 * The protocol parameters M2 phase-1 validation needs, read positionally from the Conway PParams
 * array (order per cardano-ledger {@code EncCBOR (ConwayPParams Identity)}): the linear min-fee
 * coefficients (idx 0/1), the block-body size limit (idx 2), the max transaction size (idx 3), the
 * stake-key / pool deposits (idx 5/6), the pool-retirement horizon {@code eMax} (idx 7),
 * coins-per-UTxO-byte (idx 14), the execution-unit prices (idx 16, a {@code [priceMem, priceSteps]}
 * rational pair), the transaction execution-unit limit (idx 17), the block execution-unit limit
 * (idx 18), and the reference-script cost per byte (idx 30, the last Conway field).
 *
 * <p>{@code priceMem}/{@code priceSteps} are the Plutus execution-unit prices (lovelace per memory
 * unit / per CPU step) as exact rationals — the cardanoscan {@code priceMem}/{@code priceSteps}
 * fields (task&nbsp;#59). {@link Ratio#ZERO} means "no execution-price info" (a pre-Alonzo
 * snapshot, or a partial genesis-seeded value), distinct from a genuine price.
 *
 * <p><b>Record-component order ≠ wire order.</b> {@code priceMem}/{@code priceSteps} and {@code
 * maxBlockHeaderSize} are the trailing components (so the pre-existing convenience constructors
 * keep their arities), even though they decode from wire idx 16 and idx 4 — the decoder assigns
 * every field explicitly, so the Java order is immaterial.
 *
 * <p>Consider using a Builder pattern in the future to avoid constructor explosion as more
 * parameters are added.
 */
public record ProtocolParams(
    long minFeeA,
    long minFeeB,
    long keyDeposit,
    long poolDeposit,
    long maxTxSize,
    long coinsPerUtxoByte,
    Ratio minFeeRefScriptCostPerByte,
    long collateralPercentage,
    long maxValSize,
    long maxCollateralInputs,
    long maxTxExUnitsMem,
    long maxTxExUnitsSteps,
    long govActionDeposit,
    CostModels costModels,
    Ratio priceMem,
    Ratio priceSteps,
    long maxBlockBodySize,
    long maxBlockExUnitsMem,
    long maxBlockExUnitsSteps,
    long drepDeposit,
    long eMax,
    long maxRefScriptSizePerTx,
    long maxRefScriptSizePerBlock,
    long maxBlockHeaderSize,
    long minPoolCost,
    boolean maxTxExUnitsPresent,
    long refScriptCostStride,
    Ratio refScriptCostMultiplier,
    boolean maxTxSizePresent,
    boolean maxValSizePresent,
    boolean depositsPresent,
    boolean drepAndProposalDepositsPresent) {

  /**
   * LED36-1: whether the {@code maxTxExUnits} caps are governed (set) as opposed to defaulted.
   * Convenience constructors that default {@code maxTxExUnitsMem}/{@code maxTxExUnitsSteps} to
   * {@code 0} pass {@code false} (no check — the pre-LED36-1 posture); the compact constructor
   * additionally treats explicitly supplied positive caps as present, and {@link SnapshotLoader}
   * passes {@code true} whenever the served array carries the field ({@code fieldCount > 30}), even
   * for a governed {@code 0} (which then rejects any positive execution budget, upstream {@code
   * ExUnitsTooBigUTxO} verbatim). The {@code maxTxSizePresent}/{@code maxValSizePresent} flags
   * below play the same role for the {@code maxTxSize} (update key 3) and {@code maxValSize}
   * (update key 22) caps.
   */
  public ProtocolParams {
    maxTxExUnitsPresent = maxTxExUnitsPresent || (maxTxExUnitsMem > 0 && maxTxExUnitsSteps > 0);
    maxTxSizePresent = maxTxSizePresent || maxTxSize > 0;
    maxValSizePresent = maxValSizePresent || maxValSize > 0;
    // S4-R6-C1: the four deposits are governed (set) as opposed to defaulted. Any positive
    // deposit proves a real parameter set (no tool/test default carries one); an all-zero set
    // stays unpriced unless the caller — a served-array decode, an update enactment, or a test
    // building a governed-zero — marks it present explicitly (withDepositsPresent), so a
    // governed 0 prices as 0 instead of leaving value conservation unjudged.
    depositsPresent =
        depositsPresent
            || keyDeposit > 0
            || poolDeposit > 0
            || drepDeposit > 0
            || govActionDeposit > 0;
    // LED40-1: Dijkstra-governed reference-script fee tiers default to the Conway constants when
    // the parameter set does not carry them (or carries a non-positive).
    refScriptCostStride = refScriptCostStride <= 0 ? REF_SCRIPT_COST_STRIDE : refScriptCostStride;
    refScriptCostMultiplier =
        refScriptCostMultiplier == null || refScriptCostMultiplier.compareTo(Ratio.ZERO) <= 0
            ? REF_SCRIPT_COST_MULTIPLIER
            : refScriptCostMultiplier;
  }

  /**
   * Compat overload: the pre-T25 28-arg canonical signature (no {@code maxTxSizePresent}, no {@code
   * maxValSizePresent}). Presence is derived from the values, so existing 28-arg callers and the
   * short compat constructors below keep their exact posture: a positive cap is enforced, a
   * defaulted {@code 0} leaves the cap unchecked.
   */
  public ProtocolParams(
      long minFeeA,
      long minFeeB,
      long keyDeposit,
      long poolDeposit,
      long maxTxSize,
      long coinsPerUtxoByte,
      Ratio minFeeRefScriptCostPerByte,
      long collateralPercentage,
      long maxValSize,
      long maxCollateralInputs,
      long maxTxExUnitsMem,
      long maxTxExUnitsSteps,
      long govActionDeposit,
      CostModels costModels,
      Ratio priceMem,
      Ratio priceSteps,
      long maxBlockBodySize,
      long maxBlockExUnitsMem,
      long maxBlockExUnitsSteps,
      long drepDeposit,
      long eMax,
      long maxRefScriptSizePerTx,
      long maxRefScriptSizePerBlock,
      long maxBlockHeaderSize,
      long minPoolCost,
      boolean maxTxExUnitsPresent,
      long refScriptCostStride,
      Ratio refScriptCostMultiplier) {
    this(
        minFeeA,
        minFeeB,
        keyDeposit,
        poolDeposit,
        maxTxSize,
        coinsPerUtxoByte,
        minFeeRefScriptCostPerByte,
        collateralPercentage,
        maxValSize,
        maxCollateralInputs,
        maxTxExUnitsMem,
        maxTxExUnitsSteps,
        govActionDeposit,
        costModels,
        priceMem,
        priceSteps,
        maxBlockBodySize,
        maxBlockExUnitsMem,
        maxBlockExUnitsSteps,
        drepDeposit,
        eMax,
        maxRefScriptSizePerTx,
        maxRefScriptSizePerBlock,
        maxBlockHeaderSize,
        minPoolCost,
        maxTxExUnitsPresent,
        refScriptCostStride,
        refScriptCostMultiplier,
        maxTxSize > 0,
        maxValSize > 0,
        false,
        false);
  }

  /** The 32-component form: the Conway drep/proposal deposits are not marked present. */
  public ProtocolParams(
      long minFeeA,
      long minFeeB,
      long keyDeposit,
      long poolDeposit,
      long maxTxSize,
      long coinsPerUtxoByte,
      Ratio minFeeRefScriptCostPerByte,
      long collateralPercentage,
      long maxValSize,
      long maxCollateralInputs,
      long maxTxExUnitsMem,
      long maxTxExUnitsSteps,
      long govActionDeposit,
      CostModels costModels,
      Ratio priceMem,
      Ratio priceSteps,
      long maxBlockBodySize,
      long maxBlockExUnitsMem,
      long maxBlockExUnitsSteps,
      long drepDeposit,
      long eMax,
      long maxRefScriptSizePerTx,
      long maxRefScriptSizePerBlock,
      long maxBlockHeaderSize,
      long minPoolCost,
      boolean maxTxExUnitsPresent,
      long refScriptCostStride,
      Ratio refScriptCostMultiplier,
      boolean maxTxSizePresent,
      boolean maxValSizePresent,
      boolean depositsPresent) {
    this(
        minFeeA,
        minFeeB,
        keyDeposit,
        poolDeposit,
        maxTxSize,
        coinsPerUtxoByte,
        minFeeRefScriptCostPerByte,
        collateralPercentage,
        maxValSize,
        maxCollateralInputs,
        maxTxExUnitsMem,
        maxTxExUnitsSteps,
        govActionDeposit,
        costModels,
        priceMem,
        priceSteps,
        maxBlockBodySize,
        maxBlockExUnitsMem,
        maxBlockExUnitsSteps,
        drepDeposit,
        eMax,
        maxRefScriptSizePerTx,
        maxRefScriptSizePerBlock,
        maxBlockHeaderSize,
        minPoolCost,
        maxTxExUnitsPresent,
        refScriptCostStride,
        refScriptCostMultiplier,
        maxTxSizePresent,
        maxValSizePresent,
        depositsPresent,
        false);
  }

  /**
   * NDC-4 POOL: {@link #minPoolCost} when the served array carries none, a tool/test parameter set
   * and every compat constructor. {@code 0} is "unset": {@code StakePoolCostTooLowPOOL} is then not
   * judged, the same posture {@code keyDeposit}/{@code drepDeposit} take on a tool/test path (a
   * zero minimum is also what a genuine {@code minPoolCost = 0} network would enforce, so the two
   * agree).
   */
  public static final long MIN_POOL_COST_UNSET = 0L;

  /**
   * {@link #maxRefScriptSizePerTx} when the served array does not carry the field — every Conway
   * (31-entry) array. The per-transaction reference-script cap then falls back to Conway's
   * hardcoded {@link LedgerValidator#MAX_REF_SCRIPT_SIZE_PER_TX}.
   */
  public static final long MAX_REF_SCRIPT_SIZE_PER_TX_UNSET = -1L;

  /**
   * {@link #maxRefScriptSizePerBlock} when the served array does not carry the field — every Conway
   * (31-entry) array. The per-block reference-script cap then falls back to Conway's hardcoded
   * {@link LedgerValidator#MAX_REF_SCRIPT_SIZE_PER_BLOCK}.
   */
  public static final long MAX_REF_SCRIPT_SIZE_PER_BLOCK_UNSET = -1L;

  /**
   * {@link #maxBlockHeaderSize} when the parameter set does not carry it — only a served array
   * decodes the field (positional index 4). A zero cap is unset: the header-size envelope check
   * ({@code HeaderSizeTooLarge}) is skipped, never a zero-byte ceiling.
   */
  public static final long MAX_BLOCK_HEADER_SIZE_UNSET = 0L;

  /**
   * {@link #maxBlockExUnitsMem}/{@link #maxBlockExUnitsSteps} when the constructor form does not
   * carry block-level execution-unit caps (every form short of the 19-arg canonical, which is what
   * the full snapshot load uses). A negative cap means absent/unbounded — the block ExUnits check
   * is skipped for that dimension — while an explicit {@code 0} cap rejects any nonzero block total
   * (PLT-1 fail-closed). Pre-Alonzo chains never serve the fields and never carry redeemers, so
   * absence is era-safe.
   */
  public static final long MAX_BLOCK_EX_UNITS_UNSET = -1L;

  /**
   * Compat overload: the pre-merge 23-arg canonical signature (no {@code maxBlockHeaderSize}, no
   * {@code minPoolCost}). The fields are {@link #MAX_BLOCK_HEADER_SIZE_UNSET} and {@link
   * #MIN_POOL_COST_UNSET}: only a served array decodes them (positional indices 4 and 13 on the
   * wire).
   */
  public ProtocolParams(
      long minFeeA,
      long minFeeB,
      long keyDeposit,
      long poolDeposit,
      long maxTxSize,
      long coinsPerUtxoByte,
      Ratio minFeeRefScriptCostPerByte,
      long collateralPercentage,
      long maxValSize,
      long maxCollateralInputs,
      long maxTxExUnitsMem,
      long maxTxExUnitsSteps,
      long govActionDeposit,
      CostModels costModels,
      Ratio priceMem,
      Ratio priceSteps,
      long maxBlockBodySize,
      long maxBlockExUnitsMem,
      long maxBlockExUnitsSteps,
      long drepDeposit,
      long eMax,
      long maxRefScriptSizePerTx,
      long maxRefScriptSizePerBlock) {
    this(
        minFeeA,
        minFeeB,
        keyDeposit,
        poolDeposit,
        maxTxSize,
        coinsPerUtxoByte,
        minFeeRefScriptCostPerByte,
        collateralPercentage,
        maxValSize,
        maxCollateralInputs,
        maxTxExUnitsMem,
        maxTxExUnitsSteps,
        govActionDeposit,
        costModels,
        priceMem,
        priceSteps,
        maxBlockBodySize,
        maxBlockExUnitsMem,
        maxBlockExUnitsSteps,
        drepDeposit,
        eMax,
        maxRefScriptSizePerTx,
        maxRefScriptSizePerBlock,
        MAX_BLOCK_HEADER_SIZE_UNSET,
        MIN_POOL_COST_UNSET,
        false,
        REF_SCRIPT_COST_STRIDE,
        REF_SCRIPT_COST_MULTIPLIER);
  }

  /**
   * Compat overload: the pre-FORGE-REFSCRIPT-BUDGET 22-arg canonical signature (no {@code
   * maxRefScriptSizePerBlock}). The field is {@link #MAX_REF_SCRIPT_SIZE_PER_BLOCK_UNSET}: only a
   * Dijkstra-shaped served array carries it (positional index 31, update key 34).
   */
  public ProtocolParams(
      long minFeeA,
      long minFeeB,
      long keyDeposit,
      long poolDeposit,
      long maxTxSize,
      long coinsPerUtxoByte,
      Ratio minFeeRefScriptCostPerByte,
      long collateralPercentage,
      long maxValSize,
      long maxCollateralInputs,
      long maxTxExUnitsMem,
      long maxTxExUnitsSteps,
      long govActionDeposit,
      CostModels costModels,
      Ratio priceMem,
      Ratio priceSteps,
      long maxBlockBodySize,
      long maxBlockExUnitsMem,
      long maxBlockExUnitsSteps,
      long drepDeposit,
      long eMax,
      long maxRefScriptSizePerTx) {
    this(
        minFeeA,
        minFeeB,
        keyDeposit,
        poolDeposit,
        maxTxSize,
        coinsPerUtxoByte,
        minFeeRefScriptCostPerByte,
        collateralPercentage,
        maxValSize,
        maxCollateralInputs,
        maxTxExUnitsMem,
        maxTxExUnitsSteps,
        govActionDeposit,
        costModels,
        priceMem,
        priceSteps,
        maxBlockBodySize,
        maxBlockExUnitsMem,
        maxBlockExUnitsSteps,
        drepDeposit,
        eMax,
        maxRefScriptSizePerTx,
        MAX_REF_SCRIPT_SIZE_PER_BLOCK_UNSET);
  }

  /**
   * Compat overload: the pre-RUL-81 21-arg canonical signature (no {@code maxRefScriptSizePerTx}).
   * The field is {@link #MAX_REF_SCRIPT_SIZE_PER_TX_UNSET}: only a Dijkstra-shaped served array
   * carries it (positional index 32, update key 35), and Conway's bound is not a parameter.
   */
  public ProtocolParams(
      long minFeeA,
      long minFeeB,
      long keyDeposit,
      long poolDeposit,
      long maxTxSize,
      long coinsPerUtxoByte,
      Ratio minFeeRefScriptCostPerByte,
      long collateralPercentage,
      long maxValSize,
      long maxCollateralInputs,
      long maxTxExUnitsMem,
      long maxTxExUnitsSteps,
      long govActionDeposit,
      CostModels costModels,
      Ratio priceMem,
      Ratio priceSteps,
      long maxBlockBodySize,
      long maxBlockExUnitsMem,
      long maxBlockExUnitsSteps,
      long drepDeposit,
      long eMax) {
    this(
        minFeeA,
        minFeeB,
        keyDeposit,
        poolDeposit,
        maxTxSize,
        coinsPerUtxoByte,
        minFeeRefScriptCostPerByte,
        collateralPercentage,
        maxValSize,
        maxCollateralInputs,
        maxTxExUnitsMem,
        maxTxExUnitsSteps,
        govActionDeposit,
        costModels,
        priceMem,
        priceSteps,
        maxBlockBodySize,
        maxBlockExUnitsMem,
        maxBlockExUnitsSteps,
        drepDeposit,
        eMax,
        MAX_REF_SCRIPT_SIZE_PER_TX_UNSET);
  }

  /**
   * RUL-81: the per-transaction reference-script cap this parameter set imposes. Dijkstra's is the
   * governance-updatable {@code maxRefScriptSizePerTx} (cardano-ledger {@code 9edd1c66} {@code
   * Dijkstra/PParams.hs:584}); Conway's is the constant {@code 200 * 1024} ({@code
   * Conway/PParams.hs:980}), which applies whenever the served array does not carry the field.
   */
  public long refScriptSizeCapPerTx() {
    return maxRefScriptSizePerTx >= 0
        ? maxRefScriptSizePerTx
        : LedgerValidator.MAX_REF_SCRIPT_SIZE_PER_TX;
  }

  /**
   * FORGE-REFSCRIPT-BUDGET: the per-block reference-script cap this parameter set imposes.
   * Dijkstra's is the governance-updatable {@code maxRefScriptSizePerBlock} (cardano-ledger {@code
   * a8202cd7f3} {@code Dijkstra/PParams.hs:661-672}, update key 34); Conway's is the constant
   * {@code 1024 * 1024} ({@code Conway/PParams.hs:983}), which applies whenever the served array
   * does not carry the field.
   */
  public long refScriptSizeCapPerBlock() {
    return maxRefScriptSizePerBlock >= 0
        ? maxRefScriptSizePerBlock
        : LedgerValidator.MAX_REF_SCRIPT_SIZE_PER_BLOCK;
  }

  /**
   * DIJKSTRA-PP31-FROMGENESIS: this parameter set with Dijkstra's two governed reference-script
   * caps replaced ({@link #MAX_REF_SCRIPT_SIZE_PER_TX_UNSET} / {@link
   * #MAX_REF_SCRIPT_SIZE_PER_BLOCK_UNSET} clear them). A from-genesis node has no served Dijkstra
   * array to decode them from; it takes them from {@code dijkstra-genesis.json} and the enacted
   * updates (update keys 34 and 35).
   */
  public ProtocolParams withRefScriptCaps(long perTx, long perBlock) {
    return new ProtocolParams(
        minFeeA,
        minFeeB,
        keyDeposit,
        poolDeposit,
        maxTxSize,
        coinsPerUtxoByte,
        minFeeRefScriptCostPerByte,
        collateralPercentage,
        maxValSize,
        maxCollateralInputs,
        maxTxExUnitsMem,
        maxTxExUnitsSteps,
        govActionDeposit,
        costModels,
        priceMem,
        priceSteps,
        maxBlockBodySize,
        maxBlockExUnitsMem,
        maxBlockExUnitsSteps,
        drepDeposit,
        eMax,
        perTx,
        perBlock,
        maxBlockHeaderSize,
        minPoolCost,
        maxTxExUnitsPresent,
        refScriptCostStride,
        refScriptCostMultiplier,
        maxTxSizePresent,
        maxValSizePresent,
        depositsPresent,
        drepAndProposalDepositsPresent);
  }

  /**
   * HDR27-1: this parameter set with the {@code maxBlockHeaderSize} header envelope bound replaced.
   * A served array decodes it (positional index 4); every constructor form defaults it to {@link
   * #MAX_BLOCK_HEADER_SIZE_UNSET}.
   */
  public ProtocolParams withMaxBlockHeaderSize(long maxBlockHeaderSize) {
    return new ProtocolParams(
        minFeeA,
        minFeeB,
        keyDeposit,
        poolDeposit,
        maxTxSize,
        coinsPerUtxoByte,
        minFeeRefScriptCostPerByte,
        collateralPercentage,
        maxValSize,
        maxCollateralInputs,
        maxTxExUnitsMem,
        maxTxExUnitsSteps,
        govActionDeposit,
        costModels,
        priceMem,
        priceSteps,
        maxBlockBodySize,
        maxBlockExUnitsMem,
        maxBlockExUnitsSteps,
        drepDeposit,
        eMax,
        maxRefScriptSizePerTx,
        maxRefScriptSizePerBlock,
        maxBlockHeaderSize,
        minPoolCost,
        maxTxExUnitsPresent,
        refScriptCostStride,
        refScriptCostMultiplier,
        maxTxSizePresent,
        maxValSizePresent,
        depositsPresent,
        drepAndProposalDepositsPresent);
  }

  /**
   * NDC-4 POOL: this parameter set with {@link #minPoolCost} replaced. A from-genesis parameter set
   * takes it from the Shelley genesis {@code protocolParams.minPoolCost}; a served Conway array
   * carries it at positional index 13 (see {@code SnapshotLoader}).
   */
  public ProtocolParams withMinPoolCost(long newMinPoolCost) {
    return new ProtocolParams(
        minFeeA,
        minFeeB,
        keyDeposit,
        poolDeposit,
        maxTxSize,
        coinsPerUtxoByte,
        minFeeRefScriptCostPerByte,
        collateralPercentage,
        maxValSize,
        maxCollateralInputs,
        maxTxExUnitsMem,
        maxTxExUnitsSteps,
        govActionDeposit,
        costModels,
        priceMem,
        priceSteps,
        maxBlockBodySize,
        maxBlockExUnitsMem,
        maxBlockExUnitsSteps,
        drepDeposit,
        eMax,
        maxRefScriptSizePerTx,
        maxRefScriptSizePerBlock,
        maxBlockHeaderSize,
        newMinPoolCost,
        maxTxExUnitsPresent,
        refScriptCostStride,
        refScriptCostMultiplier,
        maxTxSizePresent,
        maxValSizePresent,
        depositsPresent,
        drepAndProposalDepositsPresent);
  }

  /**
   * LED40-1: this parameter set with Dijkstra's governed reference-script fee tiers replaced
   * ({@code refScriptCostStride}, update key 36; {@code refScriptCostMultiplier}, update key 37).
   * Non-positive values fall back to the Conway constants in the compact constructor.
   */
  public ProtocolParams withRefScriptCosts(long stride, Ratio multiplier) {
    return new ProtocolParams(
        minFeeA,
        minFeeB,
        keyDeposit,
        poolDeposit,
        maxTxSize,
        coinsPerUtxoByte,
        minFeeRefScriptCostPerByte,
        collateralPercentage,
        maxValSize,
        maxCollateralInputs,
        maxTxExUnitsMem,
        maxTxExUnitsSteps,
        govActionDeposit,
        costModels,
        priceMem,
        priceSteps,
        maxBlockBodySize,
        maxBlockExUnitsMem,
        maxBlockExUnitsSteps,
        drepDeposit,
        eMax,
        maxRefScriptSizePerTx,
        maxRefScriptSizePerBlock,
        maxBlockHeaderSize,
        minPoolCost,
        maxTxExUnitsPresent,
        stride,
        multiplier,
        maxTxSizePresent,
        maxValSizePresent,
        depositsPresent,
        drepAndProposalDepositsPresent);
  }

  /**
   * LED40-1: the reference-script fee tier width this parameter set prices by — the governed {@code
   * refScriptCostStride} (Dijkstra update key 36), or {@link #REF_SCRIPT_COST_STRIDE} when the set
   * does not carry it.
   */
  public long effectiveRefScriptCostStride() {
    return refScriptCostStride <= 0 ? REF_SCRIPT_COST_STRIDE : refScriptCostStride;
  }

  /**
   * LED40-1: the reference-script fee tier growth factor this parameter set prices by — the
   * governed {@code refScriptCostMultiplier} (Dijkstra update key 37), or {@link
   * #REF_SCRIPT_COST_MULTIPLIER} when the set does not carry it.
   */
  public Ratio effectiveRefScriptCostMultiplier() {
    return refScriptCostMultiplier == null || refScriptCostMultiplier.compareTo(Ratio.ZERO) <= 0
        ? REF_SCRIPT_COST_MULTIPLIER
        : refScriptCostMultiplier;
  }

  /**
   * LED36-1: this parameter set with the {@code maxTxExUnits} presence flag replaced. {@link
   * SnapshotLoader} sets it when the served array carries the {@code maxTxExUnits} field (index 17)
   * — including a governed {@code 0}, which then rejects any positive execution budget. Tests use
   * it to build a governed-zero (or defaulted-zero) parameter set without CBOR.
   */
  public ProtocolParams withMaxTxExUnitsPresent() {
    return new ProtocolParams(
        minFeeA,
        minFeeB,
        keyDeposit,
        poolDeposit,
        maxTxSize,
        coinsPerUtxoByte,
        minFeeRefScriptCostPerByte,
        collateralPercentage,
        maxValSize,
        maxCollateralInputs,
        maxTxExUnitsMem,
        maxTxExUnitsSteps,
        govActionDeposit,
        costModels,
        priceMem,
        priceSteps,
        maxBlockBodySize,
        maxBlockExUnitsMem,
        maxBlockExUnitsSteps,
        drepDeposit,
        eMax,
        maxRefScriptSizePerTx,
        maxRefScriptSizePerBlock,
        maxBlockHeaderSize,
        minPoolCost,
        true,
        refScriptCostStride,
        refScriptCostMultiplier,
        maxTxSizePresent,
        maxValSizePresent,
        depositsPresent,
        drepAndProposalDepositsPresent);
  }

  /**
   * T25: this parameter set with the {@code maxTxSize} presence flag replaced. {@link
   * SnapshotLoader} sets it when the served array carries the {@code maxTxSize} field (index 3) —
   * including a governed {@code 0}, which then rejects any positive-size transaction. Tests use it
   * to build a governed-zero (or defaulted-zero) parameter set without CBOR.
   */
  public ProtocolParams withMaxTxSizePresent() {
    return new ProtocolParams(
        minFeeA,
        minFeeB,
        keyDeposit,
        poolDeposit,
        maxTxSize,
        coinsPerUtxoByte,
        minFeeRefScriptCostPerByte,
        collateralPercentage,
        maxValSize,
        maxCollateralInputs,
        maxTxExUnitsMem,
        maxTxExUnitsSteps,
        govActionDeposit,
        costModels,
        priceMem,
        priceSteps,
        maxBlockBodySize,
        maxBlockExUnitsMem,
        maxBlockExUnitsSteps,
        drepDeposit,
        eMax,
        maxRefScriptSizePerTx,
        maxRefScriptSizePerBlock,
        maxBlockHeaderSize,
        minPoolCost,
        maxTxExUnitsPresent,
        refScriptCostStride,
        refScriptCostMultiplier,
        true,
        maxValSizePresent,
        depositsPresent,
        drepAndProposalDepositsPresent);
  }

  /**
   * T25: this parameter set with the {@code maxValSize} presence flag replaced. {@link
   * SnapshotLoader} sets it when the served array carries the {@code maxValSize} field (index 19) —
   * including a governed {@code 0}, which then rejects any positive-size output. Tests use it to
   * build a governed-zero (or defaulted-zero) parameter set without CBOR.
   */
  public ProtocolParams withMaxValSizePresent() {
    return new ProtocolParams(
        minFeeA,
        minFeeB,
        keyDeposit,
        poolDeposit,
        maxTxSize,
        coinsPerUtxoByte,
        minFeeRefScriptCostPerByte,
        collateralPercentage,
        maxValSize,
        maxCollateralInputs,
        maxTxExUnitsMem,
        maxTxExUnitsSteps,
        govActionDeposit,
        costModels,
        priceMem,
        priceSteps,
        maxBlockBodySize,
        maxBlockExUnitsMem,
        maxBlockExUnitsSteps,
        drepDeposit,
        eMax,
        maxRefScriptSizePerTx,
        maxRefScriptSizePerBlock,
        maxBlockHeaderSize,
        minPoolCost,
        maxTxExUnitsPresent,
        refScriptCostStride,
        refScriptCostMultiplier,
        maxTxSizePresent,
        true,
        depositsPresent,
        drepAndProposalDepositsPresent);
  }

  /**
   * S4-R6-C1: this parameter set with the deposits presence flag replaced. {@link SnapshotLoader}
   * sets it when the served array carries the deposits — including governed {@code 0}s, which then
   * price as {@code 0} instead of leaving value conservation unjudged. Tests use it to build a
   * governed-zero (or defaulted-zero) parameter set without CBOR.
   */
  public ProtocolParams withDepositsPresent() {
    return new ProtocolParams(
        minFeeA,
        minFeeB,
        keyDeposit,
        poolDeposit,
        maxTxSize,
        coinsPerUtxoByte,
        minFeeRefScriptCostPerByte,
        collateralPercentage,
        maxValSize,
        maxCollateralInputs,
        maxTxExUnitsMem,
        maxTxExUnitsSteps,
        govActionDeposit,
        costModels,
        priceMem,
        priceSteps,
        maxBlockBodySize,
        maxBlockExUnitsMem,
        maxBlockExUnitsSteps,
        drepDeposit,
        eMax,
        maxRefScriptSizePerTx,
        maxRefScriptSizePerBlock,
        maxBlockHeaderSize,
        minPoolCost,
        maxTxExUnitsPresent,
        refScriptCostStride,
        refScriptCostMultiplier,
        maxTxSizePresent,
        maxValSizePresent,
        true,
        drepAndProposalDepositsPresent);
  }

  /**
   * ZD34: this parameter set marked as carrying {@code drepDeposit} and {@code govActionDeposit}
   * (the Conway-only fields of the served array, positional indices 27 and 28), so a governed
   * {@code 0} of either is a real value to enforce, as upstream does ({@code
   * Conway/Rules/GovCert.hs:214-218}, the GOV rule's {@code ProposalDepositIncorrect}). {@link
   * SnapshotLoader} sets it when the array is wide enough to carry them; a set built from the
   * Shelley genesis alone, which has no such fields, leaves them unset and unjudged.
   */
  public ProtocolParams withDrepAndProposalDepositsPresent() {
    return new ProtocolParams(
        minFeeA,
        minFeeB,
        keyDeposit,
        poolDeposit,
        maxTxSize,
        coinsPerUtxoByte,
        minFeeRefScriptCostPerByte,
        collateralPercentage,
        maxValSize,
        maxCollateralInputs,
        maxTxExUnitsMem,
        maxTxExUnitsSteps,
        govActionDeposit,
        costModels,
        priceMem,
        priceSteps,
        maxBlockBodySize,
        maxBlockExUnitsMem,
        maxBlockExUnitsSteps,
        drepDeposit,
        eMax,
        maxRefScriptSizePerTx,
        maxRefScriptSizePerBlock,
        maxBlockHeaderSize,
        minPoolCost,
        maxTxExUnitsPresent,
        refScriptCostStride,
        refScriptCostMultiplier,
        maxTxSizePresent,
        maxValSizePresent,
        depositsPresent,
        true);
  }

  /**
   * Compat overload: the pre-L-PRET 20-arg canonical signature (no {@code eMax}). {@code eMax = 0}
   * is "unset", which the pool-retirement bound treats as "do not enforce" — the same posture
   * {@code keyDeposit}/{@code govActionDeposit}/{@code drepDeposit} take on a tool/test path.
   */
  public ProtocolParams(
      long minFeeA,
      long minFeeB,
      long keyDeposit,
      long poolDeposit,
      long maxTxSize,
      long coinsPerUtxoByte,
      Ratio minFeeRefScriptCostPerByte,
      long collateralPercentage,
      long maxValSize,
      long maxCollateralInputs,
      long maxTxExUnitsMem,
      long maxTxExUnitsSteps,
      long govActionDeposit,
      CostModels costModels,
      Ratio priceMem,
      Ratio priceSteps,
      long maxBlockBodySize,
      long maxBlockExUnitsMem,
      long maxBlockExUnitsSteps,
      long drepDeposit) {
    this(
        minFeeA,
        minFeeB,
        keyDeposit,
        poolDeposit,
        maxTxSize,
        coinsPerUtxoByte,
        minFeeRefScriptCostPerByte,
        collateralPercentage,
        maxValSize,
        maxCollateralInputs,
        maxTxExUnitsMem,
        maxTxExUnitsSteps,
        govActionDeposit,
        costModels,
        priceMem,
        priceSteps,
        maxBlockBodySize,
        maxBlockExUnitsMem,
        maxBlockExUnitsSteps,
        drepDeposit,
        0L);
  }

  /**
   * Compat overload: the pre-AR4-01 19-arg canonical signature (no {@code drepDeposit}). Every
   * caller that does not source the DRep deposit — including the internal convenience-constructor
   * delegations — resolves here and gets {@code drepDeposit = 0}, which the DRep-deposit validation
   * treats as "unset, do not enforce" (the same posture keyDeposit/govActionDeposit take on a
   * tool/test path).
   */
  public ProtocolParams(
      long minFeeA,
      long minFeeB,
      long keyDeposit,
      long poolDeposit,
      long maxTxSize,
      long coinsPerUtxoByte,
      Ratio minFeeRefScriptCostPerByte,
      long collateralPercentage,
      long maxValSize,
      long maxCollateralInputs,
      long maxTxExUnitsMem,
      long maxTxExUnitsSteps,
      long govActionDeposit,
      CostModels costModels,
      Ratio priceMem,
      Ratio priceSteps,
      long maxBlockBodySize,
      long maxBlockExUnitsMem,
      long maxBlockExUnitsSteps) {
    this(
        minFeeA,
        minFeeB,
        keyDeposit,
        poolDeposit,
        maxTxSize,
        coinsPerUtxoByte,
        minFeeRefScriptCostPerByte,
        collateralPercentage,
        maxValSize,
        maxCollateralInputs,
        maxTxExUnitsMem,
        maxTxExUnitsSteps,
        govActionDeposit,
        costModels,
        priceMem,
        priceSteps,
        maxBlockBodySize,
        maxBlockExUnitsMem,
        maxBlockExUnitsSteps,
        0L);
  }

  /** The min-UTxO constant overhead (20 words × 8 bytes), per babbageMinUTxOValue. */
  public static final long MIN_UTXO_OVERHEAD = 160;

  /**
   * The reference-script fee tier width (bytes) and price growth factor — fixed Conway constants,
   * not protocol parameters (cardano-ledger {@code ppRefScriptCostStrideG} / {@code
   * ppRefScriptCostMultiplierG}: {@code knownNonZeroBounded @25_600} and {@code boundRational
   * 1.2}).
   */
  public static final long REF_SCRIPT_COST_STRIDE = 25_600;

  public static final Ratio REF_SCRIPT_COST_MULTIPLIER = Ratio.of(6, 5); // 1.2

  /** Convenience for tests that do not exercise deposits or size limits. */
  public ProtocolParams(long minFeeA, long minFeeB) {
    this(minFeeA, minFeeB, 0, 0, 0, 0, Ratio.ZERO, 0);
  }

  /** Convenience for tests that exercise deposits but not the size/min-UTxO limits. */
  public ProtocolParams(long minFeeA, long minFeeB, long keyDeposit, long poolDeposit) {
    this(minFeeA, minFeeB, keyDeposit, poolDeposit, 0, 0, Ratio.ZERO, 0);
  }

  /** Convenience for tests that exercise the size limit but not min-UTxO. */
  public ProtocolParams(
      long minFeeA, long minFeeB, long keyDeposit, long poolDeposit, long maxTxSize) {
    this(minFeeA, minFeeB, keyDeposit, poolDeposit, maxTxSize, 0, Ratio.ZERO, 0);
  }

  /** Convenience for callers without the reference-script cost (no surcharge). */
  public ProtocolParams(
      long minFeeA,
      long minFeeB,
      long keyDeposit,
      long poolDeposit,
      long maxTxSize,
      long coinsPerUtxoByte) {
    this(minFeeA, minFeeB, keyDeposit, poolDeposit, maxTxSize, coinsPerUtxoByte, Ratio.ZERO, 0);
  }

  /** Convenience for callers with the reference-script cost but no collateral-percentage check. */
  public ProtocolParams(
      long minFeeA,
      long minFeeB,
      long keyDeposit,
      long poolDeposit,
      long maxTxSize,
      long coinsPerUtxoByte,
      Ratio minFeeRefScriptCostPerByte) {
    this(
        minFeeA,
        minFeeB,
        keyDeposit,
        poolDeposit,
        maxTxSize,
        coinsPerUtxoByte,
        minFeeRefScriptCostPerByte,
        0);
  }

  /**
   * The 8-field form without the TX-8 limits (maxValSize / maxCollateralInputs / maxTxExUnits) —
   * defaults them to 0 (no check). The full snapshot load uses the 12-arg canonical constructor.
   */
  public ProtocolParams(
      long minFeeA,
      long minFeeB,
      long keyDeposit,
      long poolDeposit,
      long maxTxSize,
      long coinsPerUtxoByte,
      Ratio minFeeRefScriptCostPerByte,
      long collateralPercentage) {
    this(
        minFeeA,
        minFeeB,
        keyDeposit,
        poolDeposit,
        maxTxSize,
        coinsPerUtxoByte,
        minFeeRefScriptCostPerByte,
        collateralPercentage,
        0,
        0,
        0,
        0);
  }

  /**
   * The 12-field form without the governance-action deposit (GOV) — defaults it to 0 (no
   * proposal-deposit check). The full snapshot load uses the 13-arg canonical constructor.
   */
  public ProtocolParams(
      long minFeeA,
      long minFeeB,
      long keyDeposit,
      long poolDeposit,
      long maxTxSize,
      long coinsPerUtxoByte,
      Ratio minFeeRefScriptCostPerByte,
      long collateralPercentage,
      long maxValSize,
      long maxCollateralInputs,
      long maxTxExUnitsMem,
      long maxTxExUnitsSteps) {
    this(
        minFeeA,
        minFeeB,
        keyDeposit,
        poolDeposit,
        maxTxSize,
        coinsPerUtxoByte,
        minFeeRefScriptCostPerByte,
        collateralPercentage,
        maxValSize,
        maxCollateralInputs,
        maxTxExUnitsMem,
        maxTxExUnitsSteps,
        0);
  }

  /**
   * The 13-field form without the deployed cost models — defaults them to {@link CostModels#EMPTY}
   * (Plutus eval falls back to the vendored variant-E model), the execution-unit prices to {@link
   * Ratio#ZERO}, and block limits to 0 (no check). The full snapshot load uses the 19-arg canonical
   * constructor so phase-2 evaluates against the chain's per-PV cost model and the producer carries
   * the live block limits.
   */
  public ProtocolParams(
      long minFeeA,
      long minFeeB,
      long keyDeposit,
      long poolDeposit,
      long maxTxSize,
      long coinsPerUtxoByte,
      Ratio minFeeRefScriptCostPerByte,
      long collateralPercentage,
      long maxValSize,
      long maxCollateralInputs,
      long maxTxExUnitsMem,
      long maxTxExUnitsSteps,
      long govActionDeposit) {
    this(
        minFeeA,
        minFeeB,
        keyDeposit,
        poolDeposit,
        maxTxSize,
        coinsPerUtxoByte,
        minFeeRefScriptCostPerByte,
        collateralPercentage,
        maxValSize,
        maxCollateralInputs,
        maxTxExUnitsMem,
        maxTxExUnitsSteps,
        govActionDeposit,
        CostModels.EMPTY);
  }

  /**
   * The 14-field form with the deployed cost models but without the execution-unit prices (idx 16)
   * or block limits — defaults {@code priceMem}/{@code priceSteps} to {@link Ratio#ZERO} (no
   * execution-price info) and block execution-unit caps to {@link #MAX_BLOCK_EX_UNITS_UNSET}
   * (absent/unbounded). The full snapshot load uses the 19-arg canonical constructor ({@code
   * SnapshotLoader.decodePParamsArray}) so the served pparams carry the chain's execution prices
   * and block limits.
   */
  public ProtocolParams(
      long minFeeA,
      long minFeeB,
      long keyDeposit,
      long poolDeposit,
      long maxTxSize,
      long coinsPerUtxoByte,
      Ratio minFeeRefScriptCostPerByte,
      long collateralPercentage,
      long maxValSize,
      long maxCollateralInputs,
      long maxTxExUnitsMem,
      long maxTxExUnitsSteps,
      long govActionDeposit,
      CostModels costModels) {
    this(
        minFeeA,
        minFeeB,
        keyDeposit,
        poolDeposit,
        maxTxSize,
        coinsPerUtxoByte,
        minFeeRefScriptCostPerByte,
        collateralPercentage,
        maxValSize,
        maxCollateralInputs,
        maxTxExUnitsMem,
        maxTxExUnitsSteps,
        govActionDeposit,
        costModels,
        Ratio.ZERO,
        Ratio.ZERO,
        0,
        MAX_BLOCK_EX_UNITS_UNSET,
        MAX_BLOCK_EX_UNITS_UNSET);
  }

  /**
   * Back-compatible full form before FAD-17 added block-level packing limits. Defaults block
   * execution-unit caps to {@link #MAX_BLOCK_EX_UNITS_UNSET} (absent/unbounded) for tests and old
   * callers that only validate individual transactions.
   */
  public ProtocolParams(
      long minFeeA,
      long minFeeB,
      long keyDeposit,
      long poolDeposit,
      long maxTxSize,
      long coinsPerUtxoByte,
      Ratio minFeeRefScriptCostPerByte,
      long collateralPercentage,
      long maxValSize,
      long maxCollateralInputs,
      long maxTxExUnitsMem,
      long maxTxExUnitsSteps,
      long govActionDeposit,
      CostModels costModels,
      Ratio priceMem,
      Ratio priceSteps) {
    this(
        minFeeA,
        minFeeB,
        keyDeposit,
        poolDeposit,
        maxTxSize,
        coinsPerUtxoByte,
        minFeeRefScriptCostPerByte,
        collateralPercentage,
        maxValSize,
        maxCollateralInputs,
        maxTxExUnitsMem,
        maxTxExUnitsSteps,
        govActionDeposit,
        costModels,
        priceMem,
        priceSteps,
        0,
        MAX_BLOCK_EX_UNITS_UNSET,
        MAX_BLOCK_EX_UNITS_UNSET);
  }

  /** Minimum fee for a transaction of {@code txSizeBytes} with no reference scripts. */
  public long minFee(long txSizeBytes) {
    return minFee(txSizeBytes, 0);
  }

  /**
   * Conway minimum fee: the linear term {@code txSize*minFeeA + minFeeB} plus the tiered
   * reference-script surcharge over {@code refScriptsSize} bytes (cardano-ledger {@code
   * getConwayMinFeeTx = alonzoMinFeeTx <+> tierRefScriptFee …}). {@code refScriptsSize} is the
   * total {@code originalBytes} size of the reference scripts attached to the resolved outputs of
   * the tx's inputs ∪ reference-inputs, counted non-distinctly.
   */
  public long minFee(long txSizeBytes, long refScriptsSize) {
    return minFee(txSizeBytes, refScriptsSize, BigInteger.ZERO, BigInteger.ZERO);
  }

  /**
   * L-FEE: the full Conway minimum fee, including the execution-unit term the other overloads omit
   * because they have no redeemers to price.
   *
   * <p>cardano-ledger: {@code getConwayMinFeeTx = alonzoMinFeeTx <+> tierRefScriptFee …}, and
   * {@code alonzoMinFeeTx = shelleyMinFee <+> txscriptfee (prices pp) (totExUnits tx)}. Without the
   * {@code txscriptfee} term a script transaction clears the minimum at the price of a non-script
   * transaction of the same size — so a producer packs and forges it, and a mempool admits and
   * diffuses it, while the network charges the script fee and rejects it.
   *
   * <p>{@code totExUnits} is the sum over the transaction's redeemers, taken as {@link BigInteger}
   * so no redeemer population can overflow the aggregate before it is priced.
   *
   * <p><b>Narrowing overload.</b> L-EXU: the four-term sum does not fit a {@code long} for every
   * wire-legal input, so a rule that must not throw an {@link ArithmeticException} — anything on
   * the follow path — calls {@link #minFeeExact} instead. This form is kept for the callers that
   * only ever ask about in-range parameters (block-packing limits, tests) and throws rather than
   * wrapping.
   */
  public long minFee(
      long txSizeBytes, long refScriptsSize, BigInteger exUnitsMem, BigInteger exUnitsSteps) {
    return minFeeExact(txSizeBytes, refScriptsSize, exUnitsMem, exUnitsSteps).longValueExact();
  }

  /**
   * L-EXU: the Conway minimum fee as the unbounded integer upstream computes ({@code Coin} wraps a
   * Haskell {@code Integer}), so no wire-legal transaction can make the arithmetic itself
   * misbehave.
   *
   * <p>Every term here is attacker-influenced and none is bounded by a rule that runs first:
   *
   * <ul>
   *   <li>{@code txscriptfee} is priced from the redeemers' declared {@code ex_units}, two unranged
   *       wire {@code uint}s. 18 redeemers at {@code mem = 2^63−1} price above {@code
   *       Long.MAX_VALUE} at mainnet {@code priceMem}, and {@code Ratio.ceilingToLong} answered
   *       that with an {@link ArithmeticException} — which no follow-path frame catches.
   *   <li>Tuned just below that, the script term fits but the <em>sum</em> does not, and a {@code
   *       long} addition wraps NEGATIVE: every transaction then clears the minimum.
   *   <li>The tiered reference-script term grows as {@code 1.2^(size/25600)}; the RUL-03 cap that
   *       bounds {@code size} runs after the fee rule, not before it.
   * </ul>
   *
   * <p>Computing in {@link BigInteger} removes all three without changing a single in-range
   * verdict: a minimum above {@code Long.MAX_VALUE} is one no fee can meet (max ada supply is
   * {@code 45e15}), so upstream rejects those transactions too — this only makes bean reject them
   * as {@code FeeTooSmallUTxO} instead of halting on them.
   */
  public BigInteger minFeeExact(
      long txSizeBytes, long refScriptsSize, BigInteger exUnitsMem, BigInteger exUnitsSteps) {
    return BigInteger.valueOf(txSizeBytes)
        .multiply(uint64(minFeeA))
        .add(uint64(minFeeB))
        // LED40-1: the tiered reference-script surcharge prices by this parameter set's
        // effective stride and multiplier (governed Dijkstra values, Conway constants
        // otherwise), not the hardcoded constants.
        .add(
            tierRefScriptFeeExact(
                minFeeRefScriptCostPerByte,
                refScriptsSize,
                effectiveRefScriptCostStride(),
                effectiveRefScriptCostMultiplier()))
        .add(txScriptFeeExact(exUnitsMem, exUnitsSteps));
  }

  private static BigInteger uint64(long v) {
    return v >= 0 ? BigInteger.valueOf(v) : BigInteger.valueOf(v & Long.MAX_VALUE).setBit(63);
  }

  /**
   * {@code txscriptfee}: {@code ceiling(mem * priceMem + steps * priceSteps)} — the ceiling of ONE
   * exact rational sum (cardano-ledger {@code Alonzo/Tx.hs txscriptfee}; FEE-41).
   *
   * <p>The rounding is load-bearing in both directions. A <b>floor</b> would let a sub-lovelace
   * script cost through for nothing. A <b>per-component ceiling</b> ({@code ceil(a) + ceil(b)})
   * over-charges by up to 1 lovelace whenever both terms have fractional parts, which false-rejects
   * a transaction the network accepts — the consensus-unsafe direction for a validating follower.
   * The sum is therefore accumulated exactly and rounded exactly once.
   *
   * <p>Null prices (a tool/test {@code ProtocolParams} that never decoded key 16) price at zero,
   * matching how the other optional scalars here treat "unset". Non-positive aggregates price at
   * zero too: the dedicated {@code requireExUnits} rule is what rejects negative declared units,
   * and the fee term must never be reduced by one.
   *
   * <p>L-EXU: narrowing form. {@code ex_units} are unranged on the wire, so the exact term does not
   * always fit — the follow path calls {@link #txScriptFeeExact}.
   */
  public long txScriptFee(BigInteger exUnitsMem, BigInteger exUnitsSteps) {
    return txScriptFeeExact(exUnitsMem, exUnitsSteps).longValueExact();
  }

  /** {@link #txScriptFee} without the narrowing — see {@link #minFeeExact} (L-EXU). */
  public BigInteger txScriptFeeExact(BigInteger exUnitsMem, BigInteger exUnitsSteps) {
    BigInteger mem = exUnitsMem.signum() > 0 ? exUnitsMem : BigInteger.ZERO;
    BigInteger steps = exUnitsSteps.signum() > 0 ? exUnitsSteps : BigInteger.ZERO;
    if (mem.signum() == 0 && steps.signum() == 0) {
      return BigInteger.ZERO;
    }
    Ratio memPrice = priceMem == null ? Ratio.ZERO : priceMem;
    Ratio stepPrice = priceSteps == null ? Ratio.ZERO : priceSteps;
    Ratio total =
        new Ratio(mem, BigInteger.ONE)
            .multiply(memPrice)
            .add(new Ratio(steps, BigInteger.ONE).multiply(stepPrice));
    return total.numerator().signum() <= 0 ? BigInteger.ZERO : total.ceiling();
  }

  /**
   * {@link #txScriptFeeExact} in {@code long}: the ceiling of the exact rational sum, computed over
   * the single common denominator instead of the two intermediate {@code Ratio}s (which cost an
   * allocation and a gcd each). Throws {@link ArithmeticException} when any value, price, cross
   * product, or sum does not fit — the caller falls back to the exact path. Bit-for-bit the exact
   * result whenever it returns (a per-term floor would under-charge; the ceiling is taken once over
   * the whole sum here, exactly as there).
   */
  static long txScriptFeeLong(
      BigInteger exUnitsMem, BigInteger exUnitsSteps, Ratio memPrice, Ratio stepPrice) {
    long mem = exUnitsMem.signum() > 0 ? exUnitsMem.longValueExact() : 0L;
    long steps = exUnitsSteps.signum() > 0 ? exUnitsSteps.longValueExact() : 0L;
    Ratio mp = memPrice == null ? Ratio.ZERO : memPrice;
    Ratio sp = stepPrice == null ? Ratio.ZERO : stepPrice;
    long mpNum = mp.numerator().longValueExact();
    long mpDen = mp.denominator().longValueExact();
    long spNum = sp.numerator().longValueExact();
    long spDen = sp.denominator().longValueExact();
    // Exact numerator of mem*mp + steps*sp over mpDen*spDen (denominators stay positive: the
    // Ratio constructor normalises the sign and rejects zero).
    long num =
        Math.addExact(
            Math.multiplyExact(Math.multiplyExact(mem, mpNum), spDen),
            Math.multiplyExact(Math.multiplyExact(steps, spNum), mpDen));
    long den = Math.multiplyExact(mpDen, spDen);
    if (num <= 0) {
      return 0L;
    }
    return (num - 1) / den + 1;
  }

  /**
   * The tiered reference-script fee: the first {@link #REF_SCRIPT_COST_STRIDE} bytes are priced at
   * {@code costPerByte}, each subsequent stride at a price multiplied by {@link
   * #REF_SCRIPT_COST_MULTIPLIER}. The running price and accumulator stay exact rationals; the floor
   * is taken once over the whole sum — a faithful transcription of cardano-ledger's {@code
   * tierRefScriptFee} (a per-tier floor would diverge on fractional prices).
   */
  public static long tierRefScriptFee(Ratio costPerByte, long refScriptsSize) {
    return tierRefScriptFeeExact(costPerByte, refScriptsSize).longValueExact();
  }

  /**
   * {@link #tierRefScriptFee} without the narrowing (L-EXU). The tier price grows by a factor 1.2
   * every {@link #REF_SCRIPT_COST_STRIDE} bytes, and the RUL-03 cap that bounds {@code
   * refScriptsSize} runs <em>after</em> the fee rule — so the {@code long} form can be reached with
   * a measurement that overflows it.
   */
  public static BigInteger tierRefScriptFeeExact(Ratio costPerByte, long refScriptsSize) {
    return tierRefScriptFeeExact(
        costPerByte, refScriptsSize, REF_SCRIPT_COST_STRIDE, REF_SCRIPT_COST_MULTIPLIER);
  }

  /**
   * LED40-1: {@link #tierRefScriptFeeExact(Ratio, long)} with an explicit tier width and growth
   * factor — Dijkstra's governed {@code refScriptCostStride} (update key 36) and {@code
   * refScriptCostMultiplier} (update key 37). A non-positive stride or multiplier falls back to the
   * Conway constants so a malformed governed value prices rather than mis-prices.
   */
  public static BigInteger tierRefScriptFeeExact(
      Ratio costPerByte, long refScriptsSize, long stride, Ratio multiplier) {
    long effectiveStride = stride <= 0 ? REF_SCRIPT_COST_STRIDE : stride;
    Ratio effectiveMultiplier =
        multiplier == null || multiplier.compareTo(Ratio.ZERO) <= 0
            ? REF_SCRIPT_COST_MULTIPLIER
            : multiplier;
    Ratio acc = Ratio.ZERO;
    // HC28: an absent price (a hand- or tool-built parameter set without key 33) prices every byte
    // at zero, as txScriptFeeExact does for absent execution prices, instead of throwing.
    Ratio curTierPrice = costPerByte == null ? Ratio.ZERO : costPerByte;
    long n = refScriptsSize;
    while (n >= effectiveStride) {
      acc = acc.add(Ratio.ofLong(effectiveStride).multiply(curTierPrice));
      curTierPrice = curTierPrice.multiply(effectiveMultiplier);
      n -= effectiveStride;
    }
    return acc.add(Ratio.ofLong(n).multiply(curTierPrice)).floor();
  }

  /** Minimum coin an output of {@code serializedSize} bytes must hold. */
  public long minUtxo(long serializedSize) {
    return (MIN_UTXO_OVERHEAD + serializedSize) * coinsPerUtxoByte;
  }

  /**
   * {@link #minUtxo(long)} without the signed narrowing (LED9-3). {@code coinsPerUtxoByte} is a
   * {@code CoinPerByte}, an unsigned {@code Word64}: a value with bit 63 set is a price, not a
   * disabled rule — and {@code (160 + size) * price} can overflow a signed {@code long} long before
   * it overflows what an output can hold.
   */
  public BigInteger minUtxoExact(long serializedSize) {
    return BigInteger.valueOf(MIN_UTXO_OVERHEAD + serializedSize)
        .multiply(unsignedWord64(coinsPerUtxoByte));
  }

  /** {@code v} as an unsigned 64-bit value. */
  public static BigInteger unsignedWord64(long v) {
    return v >= 0 ? BigInteger.valueOf(v) : BigInteger.valueOf(v & Long.MAX_VALUE).setBit(63);
  }
}
