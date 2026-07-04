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
package com.zw3rk.bean.consensus;

import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;

/**
 * The Praos chain-selection view of a chain tip — the five inputs the {@link ChainOrder} comparator
 * needs, projected from a Conway header. Mirrors upstream {@code SelectView} (block number) +
 * {@code PraosTiebreakerView} (slot, issuer, issueNo, tieBreakVRF); see
 * lode/research/consensus/chain-selection.md.
 *
 * <ul>
 *   <li>{@code blockNo} — chain length; compared first (longest chain wins).
 *   <li>{@code slot} — the tip's slot; gates both tiebreaks (opcert arming needs slot equality, the
 *       VRF tiebreak a slot distance within the restricted window).
 *   <li>{@code issuer} — the block producer's identity (Blake2b-224 of the cold vkey, i.e. the pool
 *       id); equal identity arms the opcert tiebreak.
 *   <li>{@code issueNo} — the operational-cert counter; the higher wins when slot+issuer match.
 *   <li>{@code tieBreakVRF} — the raw certified VRF output (header_body field 5, element 0;
 *       <b>not</b> the proof, <b>not</b> a hash, <b>not</b> the leader value); compared as an
 *       unsigned magnitude, <b>lower is preferred</b>.
 * </ul>
 *
 * <p><b>Mutability warning:</b> {@link #issuer} and {@link #tieBreakVRF} accessors return the
 * record's internal references, not copies. Do not mutate the returned arrays.
 */
public record SelectView(long blockNo, long slot, byte[] issuer, long issueNo, byte[] tieBreakVRF) {

  public SelectView {
    issuer = issuer.clone();
    tieBreakVRF = tieBreakVRF.clone();
  }

  /**
   * Project a parsed (Conway <em>or</em> Dijkstra) block header into its {@link SelectView}. Both
   * eras carry the 10-field Praos {@code header_body} the fork-choice reads, so a Dijkstra
   * (Leios/magic-164) tip projects identically; {@link BlockHeader#requireParsed} fails loudly for
   * a pre-Conway / unknown era. (Requiring Conway here made the multi-peer fork-choice throw on
   * every Dijkstra candidate tip, wedging the follow at the Conway→Dijkstra fork — #110.)
   */
  public static SelectView from(BlockHeader header) {
    header.requireParsed();
    return new SelectView(
        header.blockNo(),
        header.slot(),
        header.issuerVkeyHash(),
        header.opcertCounter(),
        header.vrfOutput());
  }
}
