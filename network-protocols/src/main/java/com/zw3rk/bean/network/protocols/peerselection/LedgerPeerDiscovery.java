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
package com.zw3rk.bean.network.protocols.peerselection;

import com.zw3rk.bean.network.protocols.peerselection.LedgerPeers.LedgerPeersKind;
import com.zw3rk.bean.network.protocols.peerselection.LedgerPeers.PoolRelays;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.random.RandomGenerator;

/**
 * The ledger-peer discovery bridge: stake-weighted-sample {@link RelayAccessPoint}s from the
 * on-chain pool relays ({@link LedgerPeers}) and resolve each to connectable {@link PeerAddress}es
 * ({@link DnsResolver}), yielding the cold peers the governor's known set is seeded/grown with.
 * This is the seam the live node wires once the ledger-peer source (CertState pool relays) is
 * maintained live — until then the {@code pools} argument is empty and discovery returns nothing.
 */
public final class LedgerPeerDiscovery {

  private LedgerPeerDiscovery() {}

  /**
   * Sample {@code count} ledger peers (of the given kind) from {@code pools} and resolve them to a
   * deduplicated set of connectable addresses. Unresolvable relays simply contribute nothing.
   */
  public static Set<PeerAddress> discover(
      RandomGenerator rng,
      List<PoolRelays> pools,
      int count,
      LedgerPeersKind kind,
      DnsResolver resolver) {
    List<RelayAccessPoint> sampled =
        kind == LedgerPeersKind.BIG
            ? LedgerPeers.selectBig(rng, pools, count)
            : LedgerPeers.selectAll(rng, pools, count);
    Set<PeerAddress> resolved = new LinkedHashSet<>();
    for (RelayAccessPoint relay : sampled) {
      resolved.addAll(resolver.resolve(relay));
    }
    return resolved;
  }
}
