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

import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosRbFields;
import java.util.ArrayList;
import java.util.List;

/**
 * Assembles the Endorser Block (and its RB-header announcement) a VRF-elected producer forges in
 * Linear Leios (CIP-0164; M8.4) — the freeze-independent half of "forge RB+EB". Given the producer's
 * mempool transaction references and the {@code S_EB-tx} byte budget, it greedily packs references
 * (in mempool order, keeping dependent txs ordered) until the next would exceed the budget, then
 * announces the resulting EB via {@link LeiosRbFields} (its hash + structure size).
 *
 * <p>This is the EB/announcement assembly only; the surrounding RB block-body assembly + KES signing
 * over the Dijkstra header is the gated, byte-exact part (M8.4 live, on the testnet CDDL). The
 * referenced transactions are diffused/served separately ({@code LeiosFetch}).
 */
public final class EbForge {

  private EbForge() {}

  /** The forge output: the EB to diffuse, and the RB-header fields announcing it. */
  public record ForgeResult(EndorserBlock eb, LeiosRbFields rbFields) {}

  /**
   * Forge an EB from {@code candidates} (in priority order) within {@code maxEbTxBytes}, and the RB
   * fields announcing it. {@code certifiesPrevious} sets the {@code certified_eb} bit (true when this
   * RB also embeds a certificate for an earlier EB).
   */
  public static ForgeResult forge(
      List<EndorserBlock.TxRef> candidates, long maxEbTxBytes, boolean certifiesPrevious) {
    if (maxEbTxBytes < 0) {
      throw new IllegalArgumentException("maxEbTxBytes must be non-negative: " + maxEbTxBytes);
    }
    List<EndorserBlock.TxRef> packed = new ArrayList<>();
    long total = 0;
    for (EndorserBlock.TxRef ref : candidates) {
      if (total + ref.txSize() > maxEbTxBytes) {
        break; // budget exhausted; keep mempool order (don't reorder to fit a smaller later tx)
      }
      packed.add(ref);
      total += ref.txSize();
    }
    EndorserBlock eb = new EndorserBlock(packed);
    long ebStructSize = eb.encode().length; // announced_eb_size (uint32)
    LeiosRbFields rbFields = LeiosRbFields.announcing(eb.id(), ebStructSize, certifiesPrevious);
    return new ForgeResult(eb, rbFields);
  }
}
