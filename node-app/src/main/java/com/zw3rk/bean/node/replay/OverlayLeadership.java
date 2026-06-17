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

/**
 * TPraos overlay (BFT/{@code d}-schedule) leadership — the genesis-sync plan's M8.2 leadership
 * layer, first slice. While decentralisation {@code d > 0}, a fraction of slots are <b>overlay</b>
 * slots issued by the federated genesis delegates rather than won by the stake VRF lottery; at
 * {@code d == 1} (e.g. Preview at genesis) <b>every</b> block is an overlay block. The necessary
 * leadership condition for an overlay block is that its issuer's cold key is a registered genesis
 * delegate.
 *
 * <p>This checks that membership condition (cold-key hash = {@code Blake2b224(issuer_vkey)} ∈ the
 * genesis delegates). The full overlay <em>schedule</em> (which delegate is assigned to which slot)
 * and the stake VRF lottery ({@code d < 1}) are the remaining leadership work; this is the part
 * that grounds cleanly against real blocks today.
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
}
