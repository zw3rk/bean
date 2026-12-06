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

import java.util.EnumSet;
import java.util.Set;

/**
 * ISVALID-GAPS (and D-BSIZE): upstream rules that bean implements on the <b>block</b> path. Each
 * one tightens what a followed block may contain. A tightening that is wrong in one corner case
 * rejects a block that every stock node adopts: the #156 wedge, which cost 9.5 days of mainnet
 * downtime — so a rule stays COUNT-ONLY ({@link LedgerValidator#monitoredDivergenceCount}: logged
 * and applied as the chain says) until real-data evidence shows zero divergences. The mempool
 * enforces the rules that have an admission analogue, independently of this enum.
 *
 * <p>Each rule has its own property, so each flip is a separate, reversible decision — the shape
 * L-SDH uses for {@code -Dcardano.bean.scriptIntegrity.blockEnforce}. {@link #DEFAULT_ENFORCED}
 * names the rules an owner decision has already flipped to enforcing by default (WS65, 2026-10-01:
 * the follow soaks cited in each flipped rule's own javadoc found zero real-data divergences); for
 * those, the property is a kill-switch (explicit {@code =false} reverts to count-only) rather than
 * an opt-in. A rule absent from {@link #DEFAULT_ENFORCED} keeps the original opt-in shape (explicit
 * {@code =true} is required to enforce).
 */
public enum MonitoredRule {
  /**
   * {@code ConwayTreasuryValueMismatch}: {@code validateTreasuryValue} on the Phase2Valid arm of
   * LEDGER (cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Ledger.hs:379}, Dijkstra {@code
   * :421}). WS65 (2026-10-01, owner decision): enforced by default on the block path — real-data
   * follow soaks (SYNTHETIC-SOAK, preview/preprod replay) found zero divergences. {@code
   * -Dcardano.bean.treasuryValue.blockEnforce=false} is the kill-switch back to count-only.
   */
  TREASURY_VALUE("cardano.bean.treasuryValue.blockEnforce"),

  /**
   * {@code ConwayWdrlNotDelegatedToDRep}: {@code validateWithdrawalsDelegated} on the Phase2Valid
   * arm of Conway LEDGER from protocol version 10 ({@code Conway/Rules/Ledger.hs:397-398}). Removed
   * in Dijkstra. WS65 (2026-10-01, owner decision): enforced by default on the block path — see
   * {@link #TREASURY_VALUE}'s javadoc for the follow-soak evidence this flip shares. {@code
   * -Dcardano.bean.wdrlDelegated.blockEnforce=false} is the kill-switch back to count-only.
   */
  WITHDRAWALS_DELEGATED("cardano.bean.wdrlDelegated.blockEnforce"),

  /**
   * The UTXO and UTXOW rules upstream runs on an {@code is_valid = false} transaction too, because
   * they sit above the is_valid split: value conservation ({@code Babbage/Rules/Utxo.hs:393}) and
   * the full witness set ({@code Babbage/Rules/Utxow.hs}). bean checked only the collateral half.
   * WS65 (2026-10-01, owner decision): enforced by default on the block path — see {@link
   * #TREASURY_VALUE}'s javadoc for the follow-soak evidence this flip shares. The owner's selection
   * of this rule also approved fixing {@code Regression_rul03_isvalid_certs_rules_gated}'s
   * unbalanced fixture (a separate commit). {@code
   * -Dcardano.bean.invalidTxRules.blockEnforce=false} is the kill-switch back to count-only.
   */
  INVALID_TX_RULES("cardano.bean.invalidTxRules.blockEnforce"),

  /**
   * {@code BodyRefScriptsSizeTooBig}: the Conway BBODY cap on the reference scripts a whole block
   * resolves, chain-invalid transactions included ({@code Conway/Rules/Bbody.hs:323}, {@code
   * :339-379}). WS65 (2026-10-01, owner decision): enforced by default on the block path — see
   * {@link #TREASURY_VALUE}'s javadoc for the follow-soak evidence this flip shares. {@code
   * -Dcardano.bean.refScriptBlockCap.blockEnforce=false} is the kill-switch back to count-only.
   */
  REF_SCRIPT_BLOCK_CAP("cardano.bean.refScriptBlockCap.blockEnforce"),

  /**
   * L-NET-POINTER: the per-era output-address decode of {@code fromCborBothAddr} (cardano-ledger
   * {@code a8202cd7f3}, {@code Cardano/Ledger/Address.hs}) where it is stricter than bean's older
   * shape check: unused header bits, trailing bytes from protocol version 7, and the bounded
   * 32/16/16-bit pointer from version 9 ({@link Addresses#outputAddressViolation}). An address both
   * checks refuse is rejected as before; only the tightening is monitored. Since F4 the output
   * decoder refuses the version-9 tightenings of a Conway or Dijkstra output itself, and a Babbage
   * block decoded by its era arm has its trailing bytes refused at version 7, so on a decoded block
   * this counts only what a Babbage output read without its era adds.
   */
  OUTPUT_ADDRESS("cardano.bean.outputAddress.blockEnforce"),

  /**
   * {@code VRFKeyHashAlreadyRegistered} (POOL Sum 6): from protocol major 11 ({@code
   * hardforkConwayDisallowDuplicatedVRFKeys}, cardano-ledger {@code a8202cd7f3} {@code
   * Shelley/Era.hs:262}), a pool registration reusing a VRF key already registered to a different
   * pool ({@code Shelley/Rules/Pool.hs:264-306}). Enforced unconditionally at mempool admission and
   * forge; monitored here on the follow path, like every newly-added rule, pending soak evidence.
   */
  POOL_VRF_DUPLICATE("cardano.bean.poolVrfDuplicate.blockEnforce"),

  /**
   * {@code BlsKeyAlreadyRegistered} (POOL Sum 8): on the W49 Leios line only (cardano-ledger {@code
   * cf400247}, {@code Dijkstra/Rules/Pool.hs:250-268}), a pool registration reusing a BLS key
   * already registered to (or staged by) a different pool. Enforced unconditionally at mempool
   * admission and forge; monitored here on the follow path, like every newly-added rule, pending
   * soak evidence.
   */
  POOL_BLS_DUPLICATE("cardano.bean.poolBlsDuplicate.blockEnforce"),

  /**
   * D-BSIZE, {@code WrongBlockBodySizeBBODY}: the header's declared {@code block_body_size} must
   * equal the actual body size ({@code validateBlockBodySize}, cardano-ledger {@code a8202cd7f3}
   * and the Leios pin {@code d93c6546}, {@code Shelley/Rules/Bbody.hs:251-273}). Upstream measures
   * the very bytes its body hash is taken over: the four verbatim segments of a segregated body
   * ({@code Alonzo/BlockBody/Internal.hs:102,180-185}), the memoized bytes of a non-segregated
   * Dijkstra body ({@code Dijkstra/BlockBody/Internal.hs:118-119}). Judged at the fetch boundary,
   * once per received block, by {@code BlockValidator.judgeBlockBodySize}; not by the ledger.
   */
  BLOCK_BODY_SIZE("cardano.bean.blockBodySize.blockEnforce"),

  /**
   * Z-BLOCKEXU, {@code TooManyExUnits}: {@code Cardano.Ledger.Alonzo.Rules.Bbody.validateExUnits}
   * ({@code Alonzo/Rules/Bbody.hs:158-176, 221}, re-used in Conway and Dijkstra {@code
   * Bbody.hs:370}) enforces {@code pointWiseExUnits (<=) totalExUnits maxBlockExUnits} across all
   * top-level transactions in a block body ({@code txSeqBlockBodyL}). Count-only by default on the
   * block path unless {@code -Dcardano.bean.blockExUnits.blockEnforce=true} or {@code
   * cardano.bean.ratify.enact} is active (IF-BLOCKEXU-2, W4-S302-3).
   */
  BLOCK_EX_UNITS("cardano.bean.blockExUnits.blockEnforce"),

  /**
   * NDC-2, {@code MalformedScriptWitnesses} (UTXOW Sum 16) and {@code MalformedReferenceScripts}
   * (UTXOW Sum 17): {@code validateScriptsWellFormed} judges every witness script and every
   * reference script of the outputs and the collateral return ({@code
   * Babbage/Rules/Utxow.hs:249-290, 394} at cardano-ledger {@code a8202cd7f3}; tag {@code
   * cardano-ledger-conway-1.22.1.0} {@code :253-277, 378}; Dijkstra pin {@code d93c6546} {@code
   * Dijkstra/Rules/Utxow.hs:301} and, per sub-transaction level, {@code SubUtxow.hs:262-263}). A
   * Plutus script is valid iff {@code deserialiseScript} succeeds at the ledger's protocol version
   * (plutus {@code 48e9bf08f4} {@code SerialisedScript.hs:244-275}); the Plutus Core
   * language-version gate is phase 2 ({@code Eval.hs:311-316}), not well-formedness. UTXOW sits
   * above the {@code is_valid} split, so the rule binds on both arms. Enforced by default on the
   * block path: the follow soaks found zero real-data divergences, and the operational-failure
   * guard ({@link ScriptWellFormedness#isWellFormed}) keeps an interrupted decode from refusing a
   * block every stock node adopts. {@code -Dcardano.bean.scriptWellFormed.blockEnforce=false} is
   * the kill-switch back to count-only. Admission enforces independently of this enum.
   */
  SCRIPT_WELL_FORMED("cardano.bean.scriptWellFormed.blockEnforce"),

  /**
   * NDC-4 DELEG, {@code StakeKeyNotRegisteredDELEG} (DELEG Sum 3) on a delegation certificate from
   * an unregistered credential ({@code Conway/Rules/Deleg.hs:284-287} at cardano-ledger {@code
   * a8202cd7f3} and tag {@code cardano-ledger-conway-1.22.1.0}; Dijkstra pin {@code d93c6546}
   * {@code Dijkstra/Rules/Deleg.hs:8-17} reuses the Conway transition). Certificates apply in
   * order, so a registration earlier in the same transaction counts. Count-only on the block path.
   */
  DELEG_DELEGATOR_REGISTERED("cardano.bean.delegatorRegistered.blockEnforce"),

  /**
   * NDC-4 DELEG, {@code DelegateeStakePoolNotRegisteredDELEG} (DELEG Sum 6): the pool a stake
   * delegation names must be registered ({@code Conway/Rules/Deleg.hs:218-222, 231-233}, called at
   * {@code :283} for {@code ConwayDelegCert} and {@code :299} for {@code ConwayRegDelegCert};
   * cardano-ledger {@code a8202cd7f3} and tag {@code cardano-ledger-conway-1.22.1.0}, same lines).
   * A pool in retirement is still registered until POOLREAP. Count-only on the block path.
   */
  DELEG_DELEGATEE_POOL("cardano.bean.delegateePool.blockEnforce"),

  /**
   * NDC-4 DELEG, {@code DelegateeDRepNotRegisteredDELEG} (DELEG Sum 5): the DRep a vote delegation
   * names must be registered, except {@code DRepAlwaysAbstain} and {@code DRepAlwaysNoConfidence},
   * and not at all in the bootstrap phase, protocol major 9 ({@code Conway/Rules/Deleg.hs:223-229}
   * at cardano-ledger {@code a8202cd7f3}; tag {@code Era.hs:175-176}, pin {@code Era.hs:257-258}).
   * Count-only on the block path.
   */
  DELEG_DELEGATEE_DREP("cardano.bean.delegateeDRep.blockEnforce"),

  /**
   * NDC-4 POOL, {@code StakePoolCostTooLowPOOL} (POOL Sum 3): a pool registration's cost must be at
   * least {@code ppMinPoolCost} ({@code Shelley/Rules/Pool.hs:252-261} at cardano-ledger {@code
   * a8202cd7f3}; tag {@code :256-265}; Dijkstra pin {@code d93c6546} {@code
   * Dijkstra/Rules/Pool.hs:131-140}), checked after the network and metadata-hash tests and before
   * the VRF test. Count-only on the block path.
   */
  POOL_MIN_COST("cardano.bean.poolMinCost.blockEnforce"),

  /**
   * NDC-4 POOL, {@code StakePoolNotRegisteredOnKeyPOOL} (POOL Sum 0): a {@code PoolRetire} must
   * name a registered pool ({@code Shelley/Rules/Pool.hs:308} at cardano-ledger {@code a8202cd7f3};
   * tag {@code :312}; Dijkstra pin {@code d93c6546} {@code Dijkstra/Rules/Pool.hs:191}), checked
   * before the retirement-epoch bound. Count-only on the block path.
   */
  POOL_RETIRE_REGISTERED("cardano.bean.poolRetireRegistered.blockEnforce"),

  /**
   * NDC-4 committee, GOVCERT {@code ConwayCommitteeHasPreviouslyResigned} (Sum 3) and {@code
   * ConwayCommitteeIsUnknown} (Sum 5) on {@code AuthCommitteeHotKey} / {@code
   * ResignCommitteeColdKey} certificates ({@code Conway/Rules/GovCert.hs:188-207} at cardano-ledger
   * {@code a8202cd7f3}; tag {@code :191-210}; Dijkstra pin {@code d93c6546} {@code
   * Dijkstra/Rules/GovCert.hs:116} reuses the Conway transition). The resignation test comes first;
   * a cold credential is known iff it is in the enacted committee or in {@code added} of a tabled
   * {@code UpdateCommittee} proposal from before this transaction. Count-only on the block path.
   */
  COMMITTEE_CERTS("cardano.bean.committeeCerts.blockEnforce"),

  /**
   * NDC-4 committee, the committee-voter half of GOV {@code VotersDoNotExist} (GOV Sum 14: a hot
   * credential not authorised after this transaction's own certificates, {@code
   * Conway/Rules/Gov.hs:474, 593-604} at cardano-ledger {@code a8202cd7f3}; tag {@code :485,
   * 605-616}) and GOV {@code UnelectedCommitteeVoters} (Sum 18, from protocol major 11 by {@code
   * hardforkConwayDisallowUnelectedCommitteeFromVoting}: {@code Gov.hs:652-664}, {@code
   * Era.hs:262-263}; tag {@code Gov.hs:489-492}); Dijkstra pin {@code d93c6546} {@code
   * Dijkstra/Rules/Gov.hs:220} reuses the Conway transition. The DRep and pool voters belong to
   * {@link #GOV_VOTERS_EXIST}. Count-only on the block path.
   */
  COMMITTEE_VOTERS("cardano.bean.committeeVoters.blockEnforce"),

  /**
   * NDC-3 GOV, {@code VotingOnExpiredGovAction}: {@code checkVotesAreNotForExpiredActions} refuses
   * a vote on an action whose {@code gasExpiresAfter} is before the current epoch ({@code
   * Conway/Rules/Gov.hs:356-362, 607} at cardano-ledger {@code a8202cd7f3}; tag {@code :367-373,
   * 619}). Run on the known votes, after {@code VotersDoNotExist} and {@code GovActionsDoNotExist}.
   * Dijkstra (pin {@code d93c6546}) reuses the Conway transition ({@code
   * Dijkstra/Rules/Gov.hs:220}). Count-only on the block path.
   */
  GOV_VOTE_EXPIRY("cardano.bean.govVoteExpiry.blockEnforce"),

  /**
   * NDC-3 GOV, {@code InvalidPrevGovActionId}: a proposal's parent must be the root of its own
   * purpose or an action of the same purpose already in the proposal graph, an earlier proposal of
   * the same transaction included ({@code Governance/Proposals.hs:297-333} byte-identical at both
   * revisions, raised at {@code Conway/Rules/Gov.hs:564-566} at cardano-ledger {@code a8202cd7f3};
   * tag {@code :576-578}).
   *
   * <p>Enforced by default on the block path (owner decision 2026-11-14, "fix and flip"; real-data
   * soaks counted zero divergences: preview, preprod and mainnet replays, see the system-properties
   * row). It refuses only what it can judge, from the transaction and bean's record:
   *
   * <ul>
   *   <li>a parent tabled under another purpose (or an earlier proposal of the transaction of
   *       another purpose) is refused with or without the enacted roots — an action id fixes its
   *       purpose, so no state of the network places it;
   *   <li>no parent beside an enacted root is refused only with the roots known (a leg across an
   *       epoch boundary, or a stale RATIFY chain, has none) and only for a root an exact source
   *       gave (a snapshot's {@code pRoots}); a root only bean's own RATIFY tally vouches for
   *       ({@code EnactedGovView.ownTallyRoots}) is counted, never refused (R1);
   *   <li>a named parent that is neither the root nor tabled nor an earlier proposal of the
   *       transaction rests on the tabled set being complete: counted, never refused.
   * </ul>
   *
   * Admission is strict regardless. {@code -Dcardano.bean.govPrevAction.blockEnforce=false} is the
   * kill-switch back to count-only.
   */
  GOV_PREV_ACTION("cardano.bean.govPrevAction.blockEnforce"),

  /**
   * NDC-3 GOV, the DRep and stake-pool half of {@code VotersDoNotExist} (GOV Sum 14): a voter that
   * is not registered after CERTS ({@code Conway/Rules/Gov.hs:473, 593-604} at cardano-ledger
   * {@code a8202cd7f3}; tag {@code :484, 605-616}). The committee voters belong to {@link
   * #COMMITTEE_VOTERS}. Count-only on the block path.
   */
  GOV_VOTERS_EXIST("cardano.bean.govVotersExist.blockEnforce"),

  /**
   * CN12, {@code GovActionsDoNotExist} across the transactions of one block: a vote may name only
   * an action tabled in the parent state or proposed by the same or an EARLIER valid transaction of
   * the block ({@code Conway/Rules/Gov.hs:592}, run per transaction in LEDGERS order). A vote on a
   * proposal of a LATER transaction is refused upstream; the block path judged only the parent
   * state. Default-off, count-first (OWNER 2026-12-06): every divergence is counted and logged;
   * {@code -Dcardano.bean.govVoteOrder.blockEnforce=true} rejects the block. Not in {@link
   * #DEFAULT_ENFORCED}.
   */
  GOV_VOTE_ORDER("cardano.bean.govVoteOrder.blockEnforce"),

  /**
   * NDC-3 GOV, {@code TreasuryWithdrawalReturnAccountsDoNotExist} (GOV Sum 17): outside the
   * bootstrap phase every treasury-withdrawal account must be registered after CERTS ({@code
   * Conway/Rules/Gov.hs:504-519} at cardano-ledger {@code a8202cd7f3}; tag {@code :515-530}; the
   * failure is a {@code NonEmpty AccountAddress}). Dijkstra reuses the Conway transition.
   * Count-only on the block path.
   */
  GOV_TREASURY_ACCOUNTS("cardano.bean.govTreasuryAccounts.blockEnforce"),

  /**
   * NDC-3 GOV, {@code InvalidGuardrailsScriptHash}: the guardrails script hash a {@code
   * ParameterChange} or {@code TreasuryWithdrawals} proposal carries must equal the constitution's
   * ({@code checkGuardrailsScriptHash}, {@code Conway/Rules/Gov.hs:420-426, 539-547, 557-558} at
   * cardano-ledger {@code a8202cd7f3}; tag {@code :431-437, 550-558, 569-570}). Presence
   * differences fail too. Count-only on the block path.
   */
  GOV_GUARDRAILS("cardano.bean.govGuardrails.blockEnforce"),

  /**
   * NDC-1, plutus text-argument memory per builtin semantics variant: {@code appendString}, {@code
   * equalsString} and {@code encodeUtf8} size a {@code Text} argument by character count under
   * variants A, B and C and by UTF-8 bytes {@code quot} 4 under D and E (plutus {@code 48e9bf08f4}
   * {@code ExMemoryUsage.hs:325-340}, {@code Default/Builtins.hs:1502-1582}; master {@code
   * c3077e3665} identical). The harmful direction is a variant measure that rejects a chain-valid
   * transaction; the benign one refuses an {@code is_valid = false} transaction the older measure
   * accepted. Count-only on the block path.
   */
  PLUTUS_TEXT_MEMORY("cardano.bean.plutusTextMemory.blockEnforce"),

  /**
   * W42-4b, owner decision D2: a certificate whose announcement sits in an earlier epoch. Upstream
   * clears {@code praosStateLeiosAnnouncement} on the epoch tick (ouroboros-consensus {@code
   * 840e789b} {@code PolyPraos.hs:584-585}). Count-only on the header block path until a respun
   * chain has passed at least three epoch boundaries with zero observations. {@code
   * -Dcardano.bean.leiosCertCrossEpoch.blockEnforce=true} refuses the header as {@code
   * LeiosCertWithoutAnnouncement}, which is what {@code 76bfbb096} did unconditionally. The forge
   * (W42-4a) enforces from the start and does not read this property. Not judged by {@code
   * LedgerValidator}. {@code HeaderMonitor} and {@code PeerHeaderValidator} count it, and {@code
   * /metrics} publishes {@code bean_leios_cert_cross_epoch_total}.
   */
  LEIOS_CERT_CROSS_EPOCH("cardano.bean.leiosCertCrossEpoch.blockEnforce"),

  /**
   * W42-7-R1, owner decision D2: under W42 a pool registration's VRF key must occur exactly once
   * when it is that pool's active or future key, and must be absent otherwise ({@code 9df9f98c}
   * {@code Dijkstra/Rules/Pool.hs:265-274}). Count-only on the block path until a respun chain has
   * shown the count agrees. {@code -Dcardano.bean.leiosPoolVrfOccurrence.blockEnforce=true} refuses
   * the transaction. Admission and the forge re-check enforce the count from the start and do not
   * read this property. Below W42 the block path still counts {@link #POOL_VRF_DUPLICATE}.
   */
  LEIOS_POOL_VRF_OCCURRENCE("cardano.bean.leiosPoolVrfOccurrence.blockEnforce"),

  /**
   * W42-6, owner decision D2: under W42 the invalid arm checks the declared treasury at every level
   * and the batch non-distinct reference-script size ({@code 9df9f98c} {@code
   * Dijkstra/Rules/Ledger.hs:315-330}, run at {@code :397}; {@code Dijkstra/UTxO.hs:262-275}).
   * Count-only on the block path. {@code -Dcardano.bean.leiosInvalidArm.blockEnforce=true} refuses
   * the transaction. Admission and the forge (Gate B) enforce from the start and do not read this
   * property. Below W42 the invalid arm keeps DJINVALID-1. {@code /metrics} publishes {@code
   * bean_leios_invalid_arm_total}.
   */
  LEIOS_INVALID_ARM("cardano.bean.leiosInvalidArm.blockEnforce"),

  /**
   * W42-5-R1, owner decision D2: under W42 {@code getTotalExUnits} is the top plus every
   * sub-transaction ({@code 9df9f98c} {@code Dijkstra/Tx.hs:417-422}). On a followed block the fee
   * and {@code ExUnitsTooBigUTxO} stay the top's own redeemers, and a total that would fail is
   * counted here. Count-only until a respun chain has shown the count agrees. {@code
   * -Dcardano.bean.leiosSubtxExunits.blockEnforce=true} refuses the transaction with the total's
   * own verdict. Admission and the forge enforce the total from the start and do not read this
   * property. Below W42 the total is already the top, so this rule is not judged. {@link
   * #BLOCK_EX_UNITS} remains the block-body sum. {@code /metrics} publishes {@code
   * bean_leios_subtx_exunits_total}.
   */
  LEIOS_SUBTX_EXUNITS("cardano.bean.leiosSubtxExunits.blockEnforce"),

  /**
   * CN4, {@code validateTxAuxData} ({@code Alonzo/TxAuxData.hs:363-372} at cardano-ledger {@code
   * a8202cd7f3}) runs {@code isValidScript} over every script the auxiliary data carries, and UTXOW
   * turns a failure into {@code InvalidMetadata} ({@code Shelley/Rules/Utxow.hs:453}): a Plutus
   * script under {@code #6.259} keys 2..5 that does not deserialise. A NEW rejection of
   * block-carried data without a clean history scan, so default-off and count-first (OWNER
   * 2026-12-06): a malformed auxiliary script is counted (see {@link
   * LedgerValidator#auxScriptDisagreementCount()}) and ADMITTED on every path (block, mempool,
   * forge, Dijkstra levels) until {@code -Dcardano.bean.auxScriptsWellFormed.blockEnforce=true}
   * refuses it as {@code InvalidMetadata}. Not in {@link #DEFAULT_ENFORCED}.
   */
  AUX_SCRIPTS_WELL_FORMED("cardano.bean.auxScriptsWellFormed.blockEnforce");

  /**
   * WS65 (2026-10-01, owner decision): the rules flipped to enforcing-by-default on the block path.
   * Growing this set is the flip for a rule already implemented COUNT-ONLY; each addition is its
   * own commit. A rule not in this set keeps the original opt-in default (explicit {@code =true}
   * required).
   */
  private static final Set<MonitoredRule> DEFAULT_ENFORCED =
      EnumSet.of(
          TREASURY_VALUE,
          WITHDRAWALS_DELEGATED,
          REF_SCRIPT_BLOCK_CAP,
          INVALID_TX_RULES,
          SCRIPT_WELL_FORMED,
          GOV_PREV_ACTION);

  private final String property;

  MonitoredRule(String property) {
    this.property = property;
  }

  /**
   * The system property for this rule's block-path enforcement — a kill-switch ({@code =false}
   * reverts to count-only) for a rule in {@link #DEFAULT_ENFORCED}, otherwise an opt-in ({@code
   * =true} required).
   */
  public String property() {
    return property;
  }

  /**
   * Whether this rule's block-path enforcement is on: the explicit property value if the process
   * set one, else this rule's default ({@link #DEFAULT_ENFORCED} membership).
   */
  public boolean enforcementConfigured() {
    String value = System.getProperty(property);
    if (value != null) {
      return Boolean.parseBoolean(value);
    }
    if (this == BLOCK_EX_UNITS) {
      return Enact.ratifyEnactConfigured(); // C5-PP: on unless =false
    }
    return DEFAULT_ENFORCED.contains(this);
  }

  /** Alias for {@link #enforcementConfigured()}. */
  public boolean isEnforced() {
    return enforcementConfigured();
  }
}
