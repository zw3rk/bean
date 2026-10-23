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
   * checks refuse is rejected as before; only the tightening is monitored.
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
  LEIOS_SUBTX_EXUNITS("cardano.bean.leiosSubtxExunits.blockEnforce");

  /**
   * WS65 (2026-10-01, owner decision): the rules flipped to enforcing-by-default on the block path.
   * Growing this set is the flip for a rule already implemented COUNT-ONLY; each addition is its
   * own commit. A rule not in this set keeps the original opt-in default (explicit {@code =true}
   * required).
   */
  private static final Set<MonitoredRule> DEFAULT_ENFORCED =
      EnumSet.of(TREASURY_VALUE, WITHDRAWALS_DELEGATED, REF_SCRIPT_BLOCK_CAP, INVALID_TX_RULES);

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
      return Boolean.parseBoolean(System.getProperty("cardano.bean.ratify.enact", "false"));
    }
    return DEFAULT_ENFORCED.contains(this);
  }

  /** Alias for {@link #enforcementConfigured()}. */
  public boolean isEnforced() {
    return enforcementConfigured();
  }
}
