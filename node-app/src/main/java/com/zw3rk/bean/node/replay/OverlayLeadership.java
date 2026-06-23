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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * TPraos overlay (BFT/{@code d}-schedule) leadership — the genesis-sync plan's M8.2 leadership
 * layer, first slice. While decentralisation {@code d > 0}, a fraction of slots are <b>overlay</b>
 * slots issued by the federated genesis delegates rather than won by the stake VRF lottery; at
 * {@code d == 1} (e.g. Preview at genesis) <b>every</b> block is an overlay block. The necessary
 * leadership condition for an overlay block is that its issuer's cold key is a registered genesis
 * delegate.
 *
 * <p>{@link #isRegisteredGenesisDelegate} checks the membership condition; {@link
 * #expectedActiveOverlayDelegate} computes the <em>exact</em> slot→delegate assignment (faithful to
 * cardano-ledger {@code classifyOverlaySlot}), verified to match real Preview blocks at {@code
 * d == 1}. The remaining leadership work is the stake VRF lottery (at {@code d == 0}) and the
 * {@code 0 < d < 1} overlay-vs-stake split (exact-rational {@code d} + {@code isOverlaySlot}).
 */
public final class OverlayLeadership {

  private OverlayLeadership() {}

  /**
   * Whether {@code issuerColdVkey} (a TPraos header's {@code issuer_vkey}) is a registered genesis
   * delegate of {@code genesis} — the necessary leadership condition for an overlay slot.
   */
  public static boolean isRegisteredGenesisDelegate(byte[] issuerColdVkey, ShelleyGenesis genesis) {
    String coldKeyHash = HexFormat.of().formatHex(Blake2b.hash224(issuerColdVkey));
    return genesis.delegateKeyHashes().contains(coldKeyHash);
  }

  /**
   * The cold-key hash of the genesis delegate the TPraos overlay schedule assigns to {@code slot},
   * or empty if {@code slot} is not an <em>active</em> overlay slot. Faithful to cardano-ledger
   * {@code classifyOverlaySlot}: with {@code d = decentralisationParam}, {@code asc =
   * activeSlotsCoeff}, and the epoch's first slot,
   *
   * <pre>
   *   ascInv     = floor(1 / asc)
   *   position   = ceil((slot - firstSlotOfEpoch) * d)
   *   active     = position mod ascInv == 0
   *   delegate   = sorted(genDelegs.keys)[(position / ascInv) mod n]  -&gt; its delegate cold-key hash
   * </pre>
   *
   * <p>Exact for {@code d == 1} (every slot is an overlay slot — Preview at genesis). For {@code 0
   * < d < 1} the overlay-vs-stake distinction also needs {@code isOverlaySlot} and exact-rational
   * {@code d}; that, and the stake VRF lottery at {@code d == 0}, are the remaining leadership
   * work.
   */
  public static Optional<String> expectedActiveOverlayDelegate(long slot, ShelleyGenesis genesis) {
    return expectedActiveOverlayDelegate(slot, genesis.decentralisationParam(), genesis);
  }

  /**
   * As {@link #expectedActiveOverlayDelegate(long, ShelleyGenesis)} but with an explicit <b>{@code
   * d}</b> — the decentralisation parameter <em>in force for {@code slot}'s epoch</em>, not the
   * genesis value. {@code d} falls 1→0 over the chain via pre-Conway pparam updates (which the
   * from-genesis replay tracks), so a from-genesis leadership check past the first epoch must pass
   * the per-epoch {@code d} here. Exact at {@code d == 1} (all overlay) and {@code d == 0} (none);
   * the exact-rational overlay-vs-stake split for {@code 0 < d < 1} is the remaining increment (see
   * class doc).
   */
  public static Optional<String> expectedActiveOverlayDelegate(
      long slot, double d, ShelleyGenesis genesis) {
    double asc = genesis.activeSlotsCoeff();
    if (d <= 0.0 || asc <= 0.0) {
      return Optional.empty(); // fully decentralised, or no overlay
    }
    long epochLength = genesis.epochLength();
    long firstSlotOfEpoch = Math.floorDiv(slot, epochLength) * epochLength;
    long ascInv = (long) Math.floor(1.0 / asc);
    long position = (long) Math.ceil((double) (slot - firstSlotOfEpoch) * d);
    if (ascInv <= 0 || Math.floorMod(position, ascInv) != 0) {
      return Optional.empty(); // not an active overlay slot
    }
    List<String> gkeys = genesis.genDelegs().keySet().stream().sorted().toList();
    if (gkeys.isEmpty()) {
      return Optional.empty();
    }
    int index = (int) Math.floorMod(position / ascInv, (long) gkeys.size());
    return Optional.of(genesis.genDelegs().get(gkeys.get(index)).delegateKeyHash());
  }

  /** The cold-key hash (hex) of a TPraos header's issuer vkey. */
  public static String issuerKeyHash(byte[] issuerColdVkey) {
    return HexFormat.of().formatHex(Blake2b.hash224(issuerColdVkey));
  }
}
