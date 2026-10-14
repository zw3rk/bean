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
package com.zw3rk.bean.ledger.dijkstra.plutus;

import static com.zw3rk.bean.ledger.conway.ScriptDataBuilder.b;
import static com.zw3rk.bean.ledger.conway.ScriptDataBuilder.constr;
import static com.zw3rk.bean.ledger.conway.ScriptDataBuilder.i;
import static com.zw3rk.bean.ledger.conway.ScriptDataBuilder.iBig;
import static com.zw3rk.bean.ledger.conway.ScriptDataBuilder.just;
import static com.zw3rk.bean.ledger.conway.ScriptDataBuilder.list;
import static com.zw3rk.bean.ledger.conway.ScriptDataBuilder.map;
import static com.zw3rk.bean.ledger.conway.ScriptDataBuilder.nothing;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.ScriptDataBuilder;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The Plutus V4 {@code ScriptContext} and its parts as Plutus {@code Data}: pure encoders, no
 * ledger state, no ordering.
 *
 * <p>The rule is plutus {@code 261766ad1d582bce8c86bad1af7a3b0e5355b21c} (release 1.71.0.0), the
 * plutus of cardano-ledger {@code 505fa722} (rc-2026w41), whose {@code PlutusV4} scripts receive
 * {@code toData} of {@code PlutusLedgerApi.V4.ScriptContext} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:582-601} there). Paths below are
 * under {@code plutus-ledger-api/src/PlutusLedgerApi/} at that revision. Two encoding rules cover
 * every V4 type:
 *
 * <ul>
 *   <li><b>A product is a Data {@code List} of its fields</b>, in declaration order, not {@code
 *       Constr 0}: {@code makeIsDataSchemaAsList} ({@code ScriptContext}, {@code TxInfo}, {@code
 *       TxInInfo}, {@code TopTxInfo}, {@code TopTxInfoSimplified}, {@code V4/Contexts.hs:651-677};
 *       {@code TxOut}, {@code V4/Tx.hs:125}; {@code Address}, {@code V4/Address.hs:129}; {@code
 *       POSIXTimeRange}, {@code V4/Time.hs:50}), or {@code ListEncoded} of a V3 product, which
 *       emits the V3 {@code Constr 0 fields} as {@code List fields} ({@code V4/Internal.hs:18-21};
 *       {@code TxOutRef}, {@code V4/Tx.hs:56-61}; {@code GovernanceActionId}, {@code
 *       ProtocolVersion}, {@code Constitution}, {@code Committee}, {@code ProposalProcedure},
 *       {@code V4/Contexts.hs:107-259}; {@code Rational}, {@code V4/Ratio.hs:35-56}; {@code
 *       AssetClass}, {@code V4/Value.hs:37-43}).
 *   <li><b>A sum is {@code Constr index fields}</b> with the index {@code makeIsDataSchemaIndexed}
 *       gives the constructor ({@code GovernanceAction} {@code V4/Contexts.hs:217-226}, {@code
 *       AccountBalanceInterval} {@code :273-280}, {@code TxCert} {@code :622-636}, {@code
 *       ScriptPurpose} {@code :639-649}, {@code ScriptInfo} {@code :664-674}).
 * </ul>
 *
 * <p>Types V4 reuses keep their V1-V3 encoding ({@code Credential}, {@code DRep}, {@code
 * Delegatee}, {@code Voter}, {@code Vote}, {@code OutputDatum}, {@code Maybe}, {@code Value},
 * {@code MintValue}), and newtypes are transparent ({@code AccountId}, {@code
 * ColdCommitteeCredential}, {@code HotCommitteeCredential}, {@code DRepCredential} are their {@code
 * Credential}; {@code AccountBalanceIntervals} is its map; {@code TxId}, {@code ScriptHash}, {@code
 * CurrencySymbol}, {@code TokenName}, {@code PubKeyHash} and {@code DatumHash} are a bare {@code
 * B}; {@code Lovelace} and {@code POSIXTime} a bare {@code I}). The primitives are {@link
 * ScriptDataBuilder}'s, so the bytes are bean's {@code Data} representation, the same the V1-V3
 * contexts use.
 *
 * <p>Argument convention. A scalar field ({@code TxId}, a hash, {@code Integer}, {@code Lovelace})
 * is passed as its Java value: bytes, {@code long} for an index, version or time, {@link
 * BigInteger} for a {@code Lovelace} or an epoch (a {@code Word64} on the ledger side). Every other
 * field is passed as its encoded {@code Data}, built with this class or {@link ScriptDataBuilder}.
 * A {@code Maybe} is an {@link Optional} (or {@link OptionalLong}) of what the field would take. A
 * list field is the list of its elements' {@code Data}, except a list of scalars ({@code ttisIds},
 * {@code ttisRedeemerHashes}), which takes the scalars. A map field is its {@code (key Data, value
 * Data)} pairs in the order the caller fixes: plutus's {@code ToData} of an {@code AssocMap} keeps
 * list order ({@code PlutusTx/AssocMap.hs:101-102}), so the ledger's order is the caller's job (as
 * in {@code ScriptContextBuilder}).
 *
 * <p>No production caller yet: Plutus V4 step L2 of the w41 work (J4). The level {@code TxInfo}
 * (L3), the {@code TopTxInfo} of a top-level guard (L4) and Dijkstra phase 2 (L5) build on it, all
 * gated on {@code LeiosPrototype.W41}.
 */
public final class PlutusV4Data {

  private PlutusV4Data() {}

  // ---- reused V1-V3 sums ---------------------------------------------------

  /** {@code PubKeyCredential} = {@code Constr 0 [B hash]} ({@code V1/Credential.hs:75}). */
  public static byte[] pubKeyCredential(byte[] keyHash) {
    return constr(0, List.of(b(keyHash)));
  }

  /** {@code ScriptCredential} = {@code Constr 1 [B hash]} ({@code V1/Credential.hs:75}). */
  public static byte[] scriptCredential(byte[] scriptHash) {
    return constr(1, List.of(b(scriptHash)));
  }

  /** A ledger {@link Credential}; also every newtype over it (account id, committee, DRep). */
  public static byte[] credential(Credential credential) {
    return ScriptDataBuilder.credential(credential);
  }

  /** {@code DRep} = {@code Constr 0 [DRepCredential]} ({@code V3/Contexts.hs}, reused). */
  public static byte[] drep(byte[] drepCredential) {
    return constr(0, List.of(drepCredential));
  }

  /** {@code DRepAlwaysAbstain} = {@code Constr 1 []}. */
  public static byte[] drepAlwaysAbstain() {
    return constr(1, List.of());
  }

  /** {@code DRepAlwaysNoConfidence} = {@code Constr 2 []}. */
  public static byte[] drepAlwaysNoConfidence() {
    return constr(2, List.of());
  }

  /** {@code DelegStake} = {@code Constr 0 [B poolId]}. */
  public static byte[] delegStake(byte[] poolId) {
    return constr(0, List.of(b(poolId)));
  }

  /** {@code DelegVote} = {@code Constr 1 [DRep]}. */
  public static byte[] delegVote(byte[] drep) {
    return constr(1, List.of(drep));
  }

  /** {@code DelegStakeVote} = {@code Constr 2 [B poolId, DRep]}. */
  public static byte[] delegStakeVote(byte[] poolId, byte[] drep) {
    return constr(2, List.of(b(poolId), drep));
  }

  /** {@code CommitteeVoter} = {@code Constr 0 [HotCommitteeCredential]}. */
  public static byte[] committeeVoter(byte[] hotCredential) {
    return constr(0, List.of(hotCredential));
  }

  /** {@code DRepVoter} = {@code Constr 1 [DRepCredential]}. */
  public static byte[] drepVoter(byte[] drepCredential) {
    return constr(1, List.of(drepCredential));
  }

  /** {@code StakePoolVoter} = {@code Constr 2 [B poolId]}. */
  public static byte[] stakePoolVoter(byte[] poolId) {
    return constr(2, List.of(b(poolId)));
  }

  /** {@code Vote}: {@code VoteNo} = {@code Constr 0}, {@code VoteYes} = 1, {@code Abstain} = 2. */
  public static byte[] vote(Governance.Vote vote) {
    return switch (vote) {
      case NO -> constr(0, List.of());
      case YES -> constr(1, List.of());
      case ABSTAIN -> constr(2, List.of());
    };
  }

  // ---- list-encoded products -----------------------------------------------

  /** {@code TxOutRef} = {@code List [B txId, I index]} ({@code V4/Tx.hs:56-61}). */
  public static byte[] txOutRef(byte[] txId, long index) {
    return list(List.of(b(txId), i(index)));
  }

  /** {@code TxInInfo} = {@code List [TxOutRef, TxOut]} ({@code V4/Contexts.hs:336-339, 652}). */
  public static byte[] txInInfo(byte[] txOutRef, byte[] txOut) {
    return list(List.of(txOutRef, txOut));
  }

  /**
   * {@code TxOut} = {@code List [Address, Value, OutputDatum, Maybe ScriptHash]} ({@code
   * V4/Tx.hs:77-82, 125}).
   */
  public static byte[] txOut(
      byte[] address, byte[] value, byte[] outputDatum, Optional<byte[]> referenceScriptHash) {
    return list(List.of(address, value, outputDatum, maybeB(referenceScriptHash)));
  }

  /**
   * {@code Address} = {@code List [Credential, Maybe AccountId]} ({@code V4/Address.hs:74-79,
   * 129}); the account id is its credential's {@code Data}.
   */
  public static byte[] address(byte[] paymentCredential, Optional<byte[]> stakingAccount) {
    return list(List.of(paymentCredential, maybe(stakingAccount)));
  }

  /**
   * {@code POSIXTimeRange} = {@code List [Maybe I fromInclusive, Maybe I untilExclusive]}, {@code
   * Nothing} unbounded ({@code V4/Time.hs:30-35, 50}).
   */
  public static byte[] posixTimeRange(OptionalLong fromInclusive, OptionalLong untilExclusive) {
    return list(List.of(maybeI(fromInclusive), maybeI(untilExclusive)));
  }

  /**
   * {@code GovernanceActionId} = {@code List [B txId, I index]} ({@code V4/Contexts.hs:107-117}).
   */
  public static byte[] governanceActionId(byte[] txId, long index) {
    return list(List.of(b(txId), i(index)));
  }

  /** {@code ProtocolVersion} = {@code List [I major, I minor]} ({@code V4/Contexts.hs:130-139}). */
  public static byte[] protocolVersion(long major, long minor) {
    return list(List.of(i(major), i(minor)));
  }

  /** {@code Constitution} = {@code List [Maybe ScriptHash]} ({@code V4/Contexts.hs:152-158}). */
  public static byte[] constitution(Optional<byte[]> guardrailScriptHash) {
    return list(List.of(maybeB(guardrailScriptHash)));
  }

  /**
   * {@code Committee} = {@code List [Map ColdCommitteeCredential I, Rational]} ({@code
   * V4/Contexts.hs:171-179}).
   */
  public static byte[] committee(List<byte[][]> members, byte[] quorum) {
    return list(List.of(map(members), quorum));
  }

  /**
   * {@code Rational} = {@code List [I numerator, I denominator]} ({@code V4/Ratio.hs:35-56} over
   * plutus-tx's pair, {@code PlutusTx/Ratio.hs:156-158}). A {@link Ratio} is always reduced with a
   * positive denominator, which is what plutus-tx's {@code unsafeRatio} holds and what the ledger's
   * {@code fromHaskellRatio . unboundRational} gives (cardano-ledger {@code 505fa722} {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs:1057-1058}).
   */
  public static byte[] rational(Ratio ratio) {
    return list(List.of(iBig(ratio.numerator()), iBig(ratio.denominator())));
  }

  /**
   * {@code ProposalProcedure} = {@code List [I deposit, Credential returnAddress,
   * GovernanceAction]} ({@code V4/Contexts.hs:228-238}).
   */
  public static byte[] proposalProcedure(
      BigInteger deposit, byte[] returnCredential, byte[] governanceAction) {
    return list(List.of(iBig(deposit), returnCredential, governanceAction));
  }

  /**
   * {@code AssetClass} = {@code List [B currencySymbol, B tokenName]} ({@code V4/Value.hs:37-43}).
   */
  public static byte[] assetClass(byte[] currencySymbol, byte[] tokenName) {
    return list(List.of(b(currencySymbol), b(tokenName)));
  }

  /**
   * {@code TxInfo}: a {@code List} of these 19 fields in this order ({@code V4/Contexts.hs:349-369,
   * 655}).
   *
   * @param id {@code txInfoId}, the transaction id ({@code B})
   * @param subTxIx {@code txInfoSubTxIx}, {@code Maybe I}: empty at the top level
   * @param inputs {@code [TxInInfo]}
   * @param referenceInputs {@code [TxInInfo]}
   * @param outputs {@code [TxOut]}
   * @param mint the {@code MintValue} {@code Data}
   * @param txCerts {@code [TxCert]}
   * @param withdrawals {@code Map Credential Lovelace}
   * @param directDeposits {@code Map Credential Lovelace}
   * @param accountBalanceIntervals {@code Map AccountId AccountBalanceInterval}
   * @param validRange the {@code POSIXTimeRange} {@code Data}
   * @param guards {@code [Credential]}
   * @param requiredTopLevelGuards {@code Map Credential (Maybe Datum)}
   * @param redeemers {@code Map ScriptPurpose Redeemer}
   * @param data {@code Map DatumHash Datum}
   * @param votes {@code Map Voter (Map GovernanceActionId Vote)}
   * @param proposalProcedures {@code [ProposalProcedure]}
   * @param currentTreasuryAmount {@code Maybe Lovelace}
   * @param treasuryDonation {@code Lovelace}, a plain {@code I} (0 included, unlike V3's {@code
   *     Maybe})
   */
  public record TxInfo(
      byte[] id,
      OptionalLong subTxIx,
      List<byte[]> inputs,
      List<byte[]> referenceInputs,
      List<byte[]> outputs,
      byte[] mint,
      List<byte[]> txCerts,
      List<byte[][]> withdrawals,
      List<byte[][]> directDeposits,
      List<byte[][]> accountBalanceIntervals,
      byte[] validRange,
      List<byte[]> guards,
      List<byte[][]> requiredTopLevelGuards,
      List<byte[][]> redeemers,
      List<byte[][]> data,
      List<byte[][]> votes,
      List<byte[]> proposalProcedures,
      Optional<BigInteger> currentTreasuryAmount,
      BigInteger treasuryDonation) {

    /** The {@code TxInfo} {@code Data}. */
    public byte[] toData() {
      return list(
          List.of(
              b(id),
              maybeI(subTxIx),
              list(inputs),
              list(referenceInputs),
              list(outputs),
              mint,
              list(txCerts),
              map(withdrawals),
              map(directDeposits),
              map(accountBalanceIntervals),
              validRange,
              list(guards),
              map(requiredTopLevelGuards),
              map(redeemers),
              map(data),
              map(votes),
              list(proposalProcedures),
              maybeIBig(currentTreasuryAmount),
              iBig(treasuryDonation)));
    }
  }

  /**
   * {@code TopTxInfoSimplified}: a {@code List} of these 18 fields in this order ({@code
   * V4/Contexts.hs:397-444, 658}).
   *
   * @param ids {@code [TxId]}, the raw ids (top-level id last)
   * @param inputs {@code [TxInInfo]}
   * @param referenceInputs {@code [TxInInfo]}
   * @param outputs {@code [TxOut]}
   * @param mints the {@code MintValue} {@code Data} of the positive quantities
   * @param burns the {@code MintValue} {@code Data} of the negative quantities
   * @param txCerts {@code [TxCert]}
   * @param withdrawals {@code Map Credential Lovelace}
   * @param directDeposits {@code Map Credential Lovelace}
   * @param validRange the {@code POSIXTimeRange} {@code Data}
   * @param guards {@code [Credential]}
   * @param requiredTopLevelGuards {@code [Credential]}
   * @param redeemerHashes {@code [ScriptHash]}, the raw hashes
   * @param data {@code Map DatumHash Datum}
   * @param votes {@code Map Voter (Map GovernanceActionId Vote)}
   * @param proposalProcedures {@code [ProposalProcedure]}
   * @param currentTreasuryAmount {@code Maybe Lovelace}
   * @param treasuryDonations {@code Lovelace}
   */
  public record TopTxInfoSimplified(
      List<byte[]> ids,
      List<byte[]> inputs,
      List<byte[]> referenceInputs,
      List<byte[]> outputs,
      byte[] mints,
      byte[] burns,
      List<byte[]> txCerts,
      List<byte[][]> withdrawals,
      List<byte[][]> directDeposits,
      byte[] validRange,
      List<byte[]> guards,
      List<byte[]> requiredTopLevelGuards,
      List<byte[]> redeemerHashes,
      List<byte[][]> data,
      List<byte[][]> votes,
      List<byte[]> proposalProcedures,
      Optional<BigInteger> currentTreasuryAmount,
      BigInteger treasuryDonations) {

    /** The {@code TopTxInfoSimplified} {@code Data}. */
    public byte[] toData() {
      return list(
          List.of(
              list(bs(ids)),
              list(inputs),
              list(referenceInputs),
              list(outputs),
              mints,
              burns,
              list(txCerts),
              map(withdrawals),
              map(directDeposits),
              validRange,
              list(guards),
              list(requiredTopLevelGuards),
              list(bs(redeemerHashes)),
              map(data),
              map(votes),
              list(proposalProcedures),
              maybeIBig(currentTreasuryAmount),
              iBig(treasuryDonations)));
    }
  }

  /**
   * {@code TopTxInfo} = {@code List [List [TxInfo], Map TxId Datum, AccountBalanceIntervals,
   * TopTxInfoSimplified]} ({@code V4/Contexts.hs:449-463, 661}).
   */
  public static byte[] topTxInfo(
      List<byte[]> subTransactions,
      List<byte[][]> datums,
      List<byte[][]> startingAccountBalanceIntervals,
      byte[] simplified) {
    return list(
        List.of(
            list(subTransactions), map(datums), map(startingAccountBalanceIntervals), simplified));
  }

  /**
   * {@code ScriptContext} = {@code List [TxInfo, Redeemer, ScriptInfo, B scriptHash]} ({@code
   * V4/Contexts.hs:492-502, 677}); the redeemer is its raw {@code Data}.
   */
  public static byte[] scriptContext(
      byte[] txInfo, byte[] redeemer, byte[] scriptInfo, byte[] scriptHash) {
    return list(List.of(txInfo, redeemer, scriptInfo, b(scriptHash)));
  }

  // ---- GovernanceAction (V4/Contexts.hs:200-226) ---------------------------

  /**
   * {@code ParameterChange} = {@code Constr 0 [Maybe GovernanceActionId, ChangedParameters, Maybe
   * ScriptHash]}.
   */
  public static byte[] parameterChange(
      Optional<byte[]> prevActionId,
      byte[] changedParameters,
      Optional<byte[]> guardrailScriptHash) {
    return constr(0, List.of(maybe(prevActionId), changedParameters, maybeB(guardrailScriptHash)));
  }

  /** {@code HardForkInitiation} = {@code Constr 1 [Maybe GovernanceActionId, ProtocolVersion]}. */
  public static byte[] hardForkInitiation(Optional<byte[]> prevActionId, byte[] protocolVersion) {
    return constr(1, List.of(maybe(prevActionId), protocolVersion));
  }

  /** {@code TreasuryWithdrawals} = {@code Constr 2 [Map Credential Lovelace, Maybe ScriptHash]}. */
  public static byte[] treasuryWithdrawals(
      List<byte[][]> withdrawals, Optional<byte[]> guardrailScriptHash) {
    return constr(2, List.of(map(withdrawals), maybeB(guardrailScriptHash)));
  }

  /** {@code NoConfidence} = {@code Constr 3 [Maybe GovernanceActionId]}. */
  public static byte[] noConfidence(Optional<byte[]> prevActionId) {
    return constr(3, List.of(maybe(prevActionId)));
  }

  /**
   * {@code UpdateCommittee} = {@code Constr 4 [Maybe GovernanceActionId, List
   * [ColdCommitteeCredential], Map ColdCommitteeCredential I, Rational]}.
   */
  public static byte[] updateCommittee(
      Optional<byte[]> prevActionId, List<byte[]> removed, List<byte[][]> added, byte[] quorum) {
    return constr(4, List.of(maybe(prevActionId), list(removed), map(added), quorum));
  }

  /** {@code NewConstitution} = {@code Constr 5 [Maybe GovernanceActionId, Constitution]}. */
  public static byte[] newConstitution(Optional<byte[]> prevActionId, byte[] constitution) {
    return constr(5, List.of(maybe(prevActionId), constitution));
  }

  /** {@code InfoAction} = {@code Constr 6 []}. */
  public static byte[] infoAction() {
    return constr(6, List.of());
  }

  // ---- AccountBalanceInterval (V4/Contexts.hs:261-293) ---------------------

  /** {@code AccountBalanceLowerBound} = {@code Constr 0 [I lower]}. */
  public static byte[] accountBalanceLowerBound(BigInteger lower) {
    return constr(0, List.of(iBig(lower)));
  }

  /** {@code AccountBalanceUpperBound} = {@code Constr 1 [I upper]}. */
  public static byte[] accountBalanceUpperBound(BigInteger upper) {
    return constr(1, List.of(iBig(upper)));
  }

  /** {@code AccountBalanceBothBounds} = {@code Constr 2 [I lower, I upper]}. */
  public static byte[] accountBalanceBothBounds(BigInteger lower, BigInteger upper) {
    return constr(2, List.of(iBig(lower), iBig(upper)));
  }

  /** {@code AccountBalanceExact} = {@code Constr 3 [I amount]}. */
  public static byte[] accountBalanceExact(BigInteger amount) {
    return constr(3, List.of(iBig(amount)));
  }

  /**
   * {@code AccountBalanceIntervals}, a newtype over {@code Map AccountId AccountBalanceInterval}.
   */
  public static byte[] accountBalanceIntervals(List<byte[][]> intervals) {
    return map(intervals);
  }

  // ---- TxCert (V4/Contexts.hs:305-316, 622-636): accounts, plain deposits ---

  /** {@code TxCertRegAccount} = {@code Constr 0 [AccountId, I deposit]}. */
  public static byte[] txCertRegAccount(byte[] account, BigInteger deposit) {
    return constr(0, List.of(account, iBig(deposit)));
  }

  /** {@code TxCertUnRegAccount} = {@code Constr 1 [AccountId, I refund]}. */
  public static byte[] txCertUnRegAccount(byte[] account, BigInteger refund) {
    return constr(1, List.of(account, iBig(refund)));
  }

  /** {@code TxCertDelegAccount} = {@code Constr 2 [AccountId, Delegatee]}. */
  public static byte[] txCertDelegAccount(byte[] account, byte[] delegatee) {
    return constr(2, List.of(account, delegatee));
  }

  /** {@code TxCertRegAccountDeleg} = {@code Constr 3 [AccountId, Delegatee, I deposit]}. */
  public static byte[] txCertRegAccountDeleg(byte[] account, byte[] delegatee, BigInteger deposit) {
    return constr(3, List.of(account, delegatee, iBig(deposit)));
  }

  /** {@code TxCertRegDRep} = {@code Constr 4 [DRepCredential, I deposit]}. */
  public static byte[] txCertRegDRep(byte[] drepCredential, BigInteger deposit) {
    return constr(4, List.of(drepCredential, iBig(deposit)));
  }

  /** {@code TxCertUpdateDRep} = {@code Constr 5 [DRepCredential]}. */
  public static byte[] txCertUpdateDRep(byte[] drepCredential) {
    return constr(5, List.of(drepCredential));
  }

  /** {@code TxCertUnRegDRep} = {@code Constr 6 [DRepCredential, I refund]}. */
  public static byte[] txCertUnRegDRep(byte[] drepCredential, BigInteger refund) {
    return constr(6, List.of(drepCredential, iBig(refund)));
  }

  /** {@code TxCertPoolRegister} = {@code Constr 7 [B poolId, B vrfKeyHash]}. */
  public static byte[] txCertPoolRegister(byte[] poolId, byte[] vrfKeyHash) {
    return constr(7, List.of(b(poolId), b(vrfKeyHash)));
  }

  /** {@code TxCertPoolRetire} = {@code Constr 8 [B poolId, I epoch]}. */
  public static byte[] txCertPoolRetire(byte[] poolId, BigInteger epoch) {
    return constr(8, List.of(b(poolId), iBig(epoch)));
  }

  /**
   * {@code TxCertAuthHotCommittee} = {@code Constr 9 [ColdCommitteeCredential,
   * HotCommitteeCredential]}.
   */
  public static byte[] txCertAuthHotCommittee(byte[] coldCredential, byte[] hotCredential) {
    return constr(9, List.of(coldCredential, hotCredential));
  }

  /** {@code TxCertResignColdCommittee} = {@code Constr 10 [ColdCommitteeCredential]}. */
  public static byte[] txCertResignColdCommittee(byte[] coldCredential) {
    return constr(10, List.of(coldCredential));
  }

  // ---- ScriptPurpose (V4/Contexts.hs:323-331, 638-649): hash first ---------

  /** {@code Minting} = {@code Constr 0 [B scriptHash, B currencySymbol]}. */
  public static byte[] minting(byte[] scriptHash, byte[] currencySymbol) {
    return constr(0, List.of(b(scriptHash), b(currencySymbol)));
  }

  /** {@code Spending} = {@code Constr 1 [B scriptHash, TxOutRef]}. */
  public static byte[] spending(byte[] scriptHash, byte[] txOutRef) {
    return constr(1, List.of(b(scriptHash), txOutRef));
  }

  /** {@code Withdrawing} = {@code Constr 2 [B scriptHash, Credential]}. */
  public static byte[] withdrawing(byte[] scriptHash, byte[] credential) {
    return constr(2, List.of(b(scriptHash), credential));
  }

  /** {@code Certifying} = {@code Constr 3 [B scriptHash, I index, TxCert]}. */
  public static byte[] certifying(byte[] scriptHash, long index, byte[] txCert) {
    return constr(3, List.of(b(scriptHash), i(index), txCert));
  }

  /** {@code Voting} = {@code Constr 4 [B scriptHash, Voter]}. */
  public static byte[] voting(byte[] scriptHash, byte[] voter) {
    return constr(4, List.of(b(scriptHash), voter));
  }

  /** {@code Proposing} = {@code Constr 5 [B scriptHash, I index, ProposalProcedure]}. */
  public static byte[] proposing(byte[] scriptHash, long index, byte[] proposal) {
    return constr(5, List.of(b(scriptHash), i(index), proposal));
  }

  /** {@code Guarding} = {@code Constr 6 [B scriptHash, I index]}, the index in the guards. */
  public static byte[] guarding(byte[] scriptHash, long index) {
    return constr(6, List.of(b(scriptHash), i(index)));
  }

  // ---- ScriptInfo (V4/Contexts.hs:468-490, 663-674): no hash ---------------

  /** {@code MintingScript} = {@code Constr 0 [B currencySymbol]}. */
  public static byte[] mintingScript(byte[] currencySymbol) {
    return constr(0, List.of(b(currencySymbol)));
  }

  /** {@code SpendingScript} = {@code Constr 1 [TxOutRef, Maybe Datum]}. */
  public static byte[] spendingScript(byte[] txOutRef, Optional<byte[]> datum) {
    return constr(1, List.of(txOutRef, maybe(datum)));
  }

  /** {@code WithdrawingScript} = {@code Constr 2 [AccountId]}. */
  public static byte[] withdrawingScript(byte[] account) {
    return constr(2, List.of(account));
  }

  /** {@code CertifyingScript} = {@code Constr 3 [I index, TxCert]}. */
  public static byte[] certifyingScript(long index, byte[] txCert) {
    return constr(3, List.of(i(index), txCert));
  }

  /** {@code VotingScript} = {@code Constr 4 [Voter]}. */
  public static byte[] votingScript(byte[] voter) {
    return constr(4, List.of(voter));
  }

  /** {@code ProposingScript} = {@code Constr 5 [I index, ProposalProcedure]}. */
  public static byte[] proposingScript(long index, byte[] proposal) {
    return constr(5, List.of(i(index), proposal));
  }

  /**
   * {@code GuardingScript} = {@code Constr 6 [I index, Maybe TopTxInfo]}: {@code Just} for a guard
   * of the top-level transaction, {@code Nothing} inside a sub-transaction ({@code
   * V4/Contexts.hs:481-487}).
   */
  public static byte[] guardingScript(long index, Optional<byte[]> topTxInfo) {
    return constr(6, List.of(i(index), maybe(topTxInfo)));
  }

  // ---- Maybe and lists of scalars ------------------------------------------

  /** {@code Maybe} of a field's {@code Data}. */
  private static byte[] maybe(Optional<byte[]> data) {
    return data.map(ScriptDataBuilder::just).orElseGet(ScriptDataBuilder::nothing);
  }

  /** {@code Maybe} of a bare {@code B} (a hash). */
  private static byte[] maybeB(Optional<byte[]> bytes) {
    return bytes.isPresent() ? just(b(bytes.get())) : nothing();
  }

  /** {@code Maybe} of a bare {@code I}. */
  private static byte[] maybeI(OptionalLong n) {
    return n.isPresent() ? just(i(n.getAsLong())) : nothing();
  }

  /** {@code Maybe} of a bare {@code I} {@code Lovelace}. */
  private static byte[] maybeIBig(Optional<BigInteger> n) {
    return n.isPresent() ? just(iBig(n.get())) : nothing();
  }

  /** Each raw byte string as a bare {@code B}. */
  private static List<byte[]> bs(List<byte[]> raw) {
    List<byte[]> out = new ArrayList<>(raw.size());
    for (byte[] r : raw) {
      out.add(b(r));
    }
    return out;
  }
}
