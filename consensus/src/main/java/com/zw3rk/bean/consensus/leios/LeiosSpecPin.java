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
package com.zw3rk.bean.consensus.leios;

/**
 * The <b>consensus-side mirror</b> of the single Leios/Dijkstra provenance pin (M9.2 P0, {@code
 * lode/plan/m9.2-authoritative-leios-eb-validation.md} §3.3). The canonical value lives in
 * {@code com.zw3rk.bean.ledger.dijkstra.LeiosSpecPin}; the {@code consensus} module cannot
 * depend on {@code ledger-dijkstra} (the {@link LeiosEbApplicator} seam is deliberately generic over
 * the ledger-state type {@code S}, so consensus never imports the concrete validator), so this class
 * restates the same pins byte-for-byte for the consensus wire seam ({@link DijkstraBlock}, the
 * {@code PraosHeader} leios fields, the {@code leios/*} vote/cert codecs).
 *
 * <p><b>Not an independent source of truth.</b> {@code LeiosSpecPinConsistencyTest} in {@code
 * node-app} (which depends on both modules) asserts this mirror equals the canonical ledger-side
 * pin field-for-field, so a re-pin that updates one and forgets the other fails closed. Update both
 * together; the canonical class is the one to reason from.
 */
public final class LeiosSpecPin {

  private LeiosSpecPin() {}

  /** Mirror of the canonical {@code LeiosSpecPin.LEDGER_COMMIT} (cardano-ledger pin). */
  public static final String LEDGER_COMMIT = "9edd1c664054803348e5f9edfa13529e4e844284";

  /** Mirror of the canonical {@code LeiosSpecPin.CDDL_SHA256} (Dijkstra CDDL sha-256). */
  public static final String CDDL_SHA256 =
      "0b74bfffc8f21cb317f82d0edb015f2ad6afcbf701a035f7ddabd31132676d47";

  /**
   * The {@code ouroboros-consensus} {@code leios-prototype} commit the deployed testnet speaks —
   * the pin the consensus wire codecs (header/body/vote/cert) actually chase
   * ({@code lode/research/leios/respin-wire-2026-07.md}).
   */
  public static final String CONSENSUS_WIRE_COMMIT = "e013c2003613af1bf675350572fa0b6752ae56ea";

  /** Mirror of the canonical {@code LeiosSpecPin.NETWORK_MAGIC} (Leios testnet magic 164). */
  public static final long NETWORK_MAGIC = 164L;

  /** Mirror of the canonical Dijkstra era arm in the BlockFetch {@code cardanoBlock} union (8). */
  public static final int ERA_BLOCK_ARM = 8;

  /** Mirror of the canonical Dijkstra protocol major version (pv-12). */
  public static final int ERA_PROTOCOL_MAJOR = 12;
}
