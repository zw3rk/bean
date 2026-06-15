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

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;

/**
 * A relay as declared in an on-chain stake-pool registration — a candidate ledger peer. Mirrors
 * {@code RelayAccessPoint} (ouroboros-network@1671947b, {@code PeerSelection/RelayAccessPoint.hs}).
 * A {@link Address} is already connectable; a {@link Domain} or {@link SrvDomain} must be DNS-
 * resolved to one or more {@link PeerAddress} before it can be dialled (the resolution seam is
 * deferred — see {@code peer-selection-governor.md}).
 */
public sealed interface RelayAccessPoint
    permits RelayAccessPoint.Address, RelayAccessPoint.Domain, RelayAccessPoint.SrvDomain {

  /** A literal IP address + port — directly connectable. */
  record Address(PeerAddress peer) implements RelayAccessPoint {}

  /** A DNS A/AAAA domain + port; resolves to one or more addresses. */
  record Domain(String name, int port) implements RelayAccessPoint {
    public Domain {
      if (name == null || name.isBlank()) {
        throw new IllegalArgumentException("relay domain must be non-blank");
      }
      if (port < 0 || port > 0xFFFF) {
        throw new IllegalArgumentException("relay port out of word16 range [0,65535]: " + port);
      }
    }
  }

  /** A DNS SRV domain (the port comes from the SRV record); resolves to one or more addresses. */
  record SrvDomain(String name) implements RelayAccessPoint {
    public SrvDomain {
      if (name == null || name.isBlank()) {
        throw new IllegalArgumentException("relay SRV domain must be non-blank");
      }
    }
  }
}
