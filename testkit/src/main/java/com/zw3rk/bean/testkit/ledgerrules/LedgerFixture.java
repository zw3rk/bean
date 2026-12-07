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
package com.zw3rk.bean.testkit.ledgerrules;

import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;

/**
 * One pragma ledger-rules fixture (an amaru {@code Transaction validation fixture}), fully
 * resolved: {@code $ref}/{@code $override} merged, every hex string decoded to bytes. The model
 * holds only JSON scalars and raw bytes; it names no ledger type, so it lives in the testkit and
 * the adapter in {@code ledger-conway} turns it into bean's ledger inputs.
 *
 * <p>The records carry {@code byte[]} components. They are not deep-compared by {@code equals}; the
 * model is read, not compared.
 *
 * @param id the five-digit id (first five characters of the file name)
 * @param title informational, may be null
 * @param description informational, may be null
 * @param category informational, may be null
 * @param network {@code mainnet}, {@code preprod}, {@code preview} or {@code testnet_<n>}
 * @param eraHistoryRef the {@code $ref} the era history came from, null when inline
 * @param eraHistoryOverrides the top-level keys the era history's {@code $override} replaced (empty
 *     when inline or not overridden)
 * @param paramsRef the {@code $ref} the protocol parameters came from, null when inline
 * @param paramOverrides the top-level keys the fixture's {@code $override} replaced
 * @param transaction the transaction CBOR
 */
public record LedgerFixture(
    String id,
    String title,
    String description,
    String category,
    String network,
    EraHistory eraHistory,
    String eraHistoryRef,
    Set<String> eraHistoryOverrides,
    Params params,
    String paramsRef,
    Set<String> paramOverrides,
    InitialState initialState,
    Point point,
    byte[] transaction,
    Expected expected) {

  /** A non-negative rational {@code numerator / denominator}, denominator at least 1. */
  public record Ratio(long numerator, long denominator) {}

  /** Plutus execution units. */
  public record ExUnits(long mem, long steps) {}

  /** A protocol version. */
  public record ProtocolVersion(long major, long minor) {}

  /** {@code min_fee_reference_scripts}: the tier size and the base and multiplier prices. */
  public record MinFeeRefScripts(long range, Ratio base, Ratio multiplier) {}

  /** The flat Plutus cost vectors; a language the fixture does not set is null. */
  public record PlutusCostModels(long[] v1, long[] v2, long[] v3) {}

  /** {@code script_execution_prices}. */
  public record ExPrices(Ratio memPrice, Ratio stepPrice) {}

  /** {@code stake_pool_voting_thresholds}. */
  public record PoolThresholds(
      Ratio motionNoConfidence,
      Ratio committeeNormal,
      Ratio committeeNoConfidence,
      Ratio hardForkInitiation,
      Ratio securityVotingThreshold) {}

  /** {@code delegate_representative_voting_thresholds}. */
  public record DRepThresholds(
      Ratio motionNoConfidence,
      Ratio committeeNormal,
      Ratio committeeNoConfidence,
      Ratio updateConstitution,
      Ratio hardForkInitiation,
      Ratio ppNetworkGroup,
      Ratio ppEconomicGroup,
      Ratio ppTechnicalGroup,
      Ratio ppGovernanceGroup,
      Ratio treasuryWithdrawal) {}

  /**
   * The 32 protocol-parameter keys of the schema, one typed field each. {@code
   * minUtxoDepositConstant} is the one extra key the shared {@code preprod-287} preset carries; it
   * is empty elsewhere.
   */
  public record Params(
      long minFeeCoefficient,
      long minFeeConstant,
      MinFeeRefScripts minFeeReferenceScripts,
      long minUtxoDepositCoefficient,
      OptionalLong minUtxoDepositConstant,
      long maxBlockBodySize,
      long maxBlockHeaderSize,
      long maxTransactionSize,
      long maxValueSize,
      long maxReferenceScriptsSize,
      long stakeCredentialDeposit,
      long stakePoolDeposit,
      long stakePoolRetirementEpochBound,
      Ratio stakePoolPledgeInfluence,
      long minStakePoolCost,
      long desiredNumberOfStakePools,
      Ratio monetaryExpansion,
      Ratio treasuryExpansion,
      long collateralPercentage,
      long maxCollateralInputs,
      PlutusCostModels plutusCostModels,
      ExPrices scriptExecutionPrices,
      ExUnits maxExecutionUnitsPerTransaction,
      ExUnits maxExecutionUnitsPerBlock,
      PoolThresholds stakePoolVotingThresholds,
      long constitutionalCommitteeMinSize,
      long constitutionalCommitteeMaxTermLength,
      long governanceActionLifetime,
      long governanceActionDeposit,
      DRepThresholds delegateRepresentativeVotingThresholds,
      long delegateRepresentativeDeposit,
      long delegateRepresentativeMaxIdleTime,
      ProtocolVersion version) {}

  /** A slot/epoch/time bound of an era. {@code time} is seconds since system start. */
  public record Bound(long time, long slot, long epoch) {}

  /**
   * One era summary. {@code end} is null for the open (current) era; {@code slotLengthMs} is the
   * schema's {@code slot_length} (milliseconds).
   */
  public record Era(
      Bound start, Bound end, long epochSizeSlots, long slotLengthMs, String eraName) {}

  /** The era history: the stability window and the eras in order. */
  public record EraHistory(long stabilityWindow, List<Era> eras) {

    /**
     * The era containing {@code slot}: the last era whose start is at or before it, provided the
     * era's end (when it has one) is after it.
     */
    public Era eraOfSlot(long slot) {
      for (Era e : eras) {
        if (slot >= e.start().slot() && (e.end() == null || slot < e.end().slot())) {
          return e;
        }
      }
      throw new IllegalArgumentException("slot " + slot + " is outside the era history");
    }

    /**
     * {@code start.epoch + (slot - start.slot) / epochSizeSlots} within the era of {@code slot}.
     */
    public long epochOfSlot(long slot) {
      Era e = eraOfSlot(slot);
      try {
        return Math.addExact(e.start().epoch(), (slot - e.start().slot()) / e.epochSizeSlots());
      } catch (ArithmeticException ex) {
        throw epochOverflow(slot, ex); // AD178
      }
    }

    private static IllegalArgumentException epochOverflow(long slot, ArithmeticException cause) {
      return new IllegalArgumentException(
          "fixture era history: epoch arithmetic for slot " + slot + " overflows 64 bits", cause);
    }

    /**
     * The exclusive end slot of the forecast window for a transaction at {@code slot}: the first
     * slot of the epoch after the one containing {@code slot}. It must lie inside the era, so the
     * window never needs a successor era.
     */
    public long horizonEndSlot(long slot) {
      Era e = eraOfSlot(slot);
      long end;
      try {
        long epoch = Math.addExact(e.start().epoch(), (slot - e.start().slot()) / e.epochSizeSlots());
        end =
            Math.addExact(
                e.start().slot(),
                Math.multiplyExact(
                    Math.addExact(epoch, 1) - e.start().epoch(), e.epochSizeSlots()));
      } catch (ArithmeticException ex) {
        throw epochOverflow(slot, ex); // AD178
      }
      if (e.end() != null && end > e.end().slot()) {
        throw new IllegalArgumentException(
            "forecast window of slot " + slot + " (end " + end + ") crosses the end of the era");
      }
      return end;
    }
  }

  /** A UTxO entry: the transaction input and output, each raw CBOR. */
  public record Utxo(byte[] inputCbor, byte[] outputCbor) {}

  /**
   * A registered stake account. {@code credentialCbor} is the CBOR of a stake credential; {@code
   * poolId} (28 bytes) and {@code drepCbor} (CBOR of a DRep) are null when the account has no such
   * delegation.
   */
  public record Account(
      byte[] credentialCbor, long deposit, long rewards, byte[] poolId, byte[] drepCbor) {}

  /** A registered DRep. */
  public record DRep(byte[] credentialCbor, long deposit, long validUntil) {}

  /**
   * A constitutional-committee member keyed by cold credential. {@code hotCbor} is null when no hot
   * credential is authorised; {@code resigned} is true for status {@code "resigned"}.
   */
  public record Committee(
      byte[] coldCbor, byte[] hotCbor, boolean resigned, OptionalLong validUntil) {}

  /** A governance action id. */
  public record ProposalId(byte[] txId, int index) {}

  /** An in-flight proposal: its id, the lineage {@code kind} string, and the last voting epoch. */
  public record Proposal(ProposalId id, String kind, long expiresAfter) {}

  /**
   * The seeded ledger state. Absent collections are empty; {@code treasury} and {@code reserves}
   * are 0 when {@code pots} (or the field) is absent; {@code guardrail} (28 bytes) and {@code
   * dormantEpochs} are null/empty when absent.
   */
  public record InitialState(
      List<Utxo> utxo,
      List<byte[]> pools,
      List<Account> accounts,
      List<DRep> dreps,
      List<Committee> committee,
      List<Proposal> proposals,
      Map<String, ProposalId> roots,
      OptionalLong dormantEpochs,
      long treasury,
      long reserves,
      byte[] guardrail) {}

  /** {@code point}: the slot of the transaction and its index in the block. */
  public record Point(long slot, long txIndex) {}

  /** What the reference implementation expects. */
  public sealed interface Expected permits Pass, Fail, DecodingFailure {}

  /** The transaction is valid. */
  public record Pass() implements Expected {}

  /**
   * The transaction fails the named predicate. {@code description} is set only for {@code
   * ValidationTagMismatch} ({@code PassedUnexpectedly} or {@code FailedUnexpectedly}).
   */
  public record Fail(String predicate, String description) implements Expected {}

  /** The transaction must fail to decode; no validation is run. */
  public record DecodingFailure() implements Expected {}
}
