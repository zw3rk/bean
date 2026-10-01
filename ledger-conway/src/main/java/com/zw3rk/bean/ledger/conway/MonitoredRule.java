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
 * ISVALID-GAPS (and D-BSIZE): upstream rules that bean implements on the <b>block</b> path but does
 * not yet enforce there. Each one tightens what a followed block may contain. A tightening that is
 * wrong in one corner case rejects a block that every stock node adopts: the #156 wedge, which cost
 * 9.5 days of mainnet downtime. Until real-data evidence shows zero divergences, the block path
 * counts a violation ({@link LedgerValidator#monitoredDivergenceCount}), logs it, and applies the
 * transaction as the chain says. The mempool enforces the rules that have an admission analogue.
 *
 * <p>Each rule has its own opt-in property, so each flip is a separate decision. The shape is the
 * one L-SDH uses for {@code -Dcardano.bean.scriptIntegrity.blockEnforce}.
 */
public enum MonitoredRule {
  /**
   * {@code ConwayTreasuryValueMismatch}: {@code validateTreasuryValue} on the Phase2Valid arm of
   * LEDGER (cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Ledger.hs:379}, Dijkstra {@code
   * :421}).
   */
  TREASURY_VALUE("cardano.bean.treasuryValue.blockEnforce"),

  /**
   * {@code ConwayWdrlNotDelegatedToDRep}: {@code validateWithdrawalsDelegated} on the Phase2Valid
   * arm of Conway LEDGER from protocol version 10 ({@code Conway/Rules/Ledger.hs:397-398}). Removed
   * in Dijkstra.
   */
  WITHDRAWALS_DELEGATED("cardano.bean.wdrlDelegated.blockEnforce"),

  /**
   * The UTXO and UTXOW rules upstream runs on an {@code is_valid = false} transaction too, because
   * they sit above the is_valid split: value conservation ({@code Babbage/Rules/Utxo.hs:393}) and
   * the full witness set ({@code Babbage/Rules/Utxow.hs}). bean checked only the collateral half.
   */
  INVALID_TX_RULES("cardano.bean.invalidTxRules.blockEnforce"),

  /**
   * {@code BodyRefScriptsSizeTooBig}: the Conway BBODY cap on the reference scripts a whole block
   * resolves, chain-invalid transactions included ({@code Conway/Rules/Bbody.hs:323}, {@code
   * :339-379}).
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
  BLOCK_BODY_SIZE("cardano.bean.blockBodySize.blockEnforce");

  private final String property;

  MonitoredRule(String property) {
    this.property = property;
  }

  /** The system property that turns block-path enforcement on ({@code =true}). */
  public String property() {
    return property;
  }

  /** Whether the process was started with this rule's block-path enforcement on. */
  public boolean enforcementConfigured() {
    return Boolean.getBoolean(property);
  }
}
