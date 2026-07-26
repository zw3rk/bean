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
package com.zw3rk.bean.node.forge;

/**
 * The authoritative on-chain verdict for a block <em>we</em> forged, as returned by a {@link
 * ForgeAdoptionOracle} that queries the real chain (Koios / KleioScan), not our own biased ChainDb.
 *
 * <p>The three states are deliberately asymmetric: {@link #ORPHANED} is only ever returned for a
 * <b>well-formed, authoritative "not on the settled chain"</b> answer. Any ambiguity — a transport
 * error, timeout, rate-limit, 5xx, or malformed body — is {@link #UNKNOWN}, never {@link
 * #ORPHANED}. A wrongly-reported ORPHANED is exactly the defect the oracle exists to fix (task
 * #150), so the type makes "we could not tell" a first-class outcome rather than folding it into a
 * false negative.
 */
public enum AdoptionStatus {
  /**
   * The real chain confirms our forged block settled (Koios has it / KleioScan's canonical hash
   * matches).
   */
  ADOPTED,
  /**
   * The real chain authoritatively does not contain our block (empty Koios result / hash mismatch).
   */
  ORPHANED,
  /**
   * We could not obtain an authoritative answer (network/HTTP error, rate-limit, malformed
   * response).
   */
  UNKNOWN
}
