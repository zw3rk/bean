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
import java.util.List;

/**
 * Resolves a {@link RelayAccessPoint} to the connectable {@link PeerAddress}es the governor/loop
 * can dial. A {@link RelayAccessPoint.Address} passes through; a {@link RelayAccessPoint.Domain}
 * (A/AAAA) or {@link RelayAccessPoint.SrvDomain} (SRV → targets) is looked up. Mirrors the role of
 * {@code resolveLedgerPeers} (ouroboros-network@1671947b, {@code RootPeersDNS/LedgerPeers.hs}).
 *
 * <p>Resolution is best-effort: an unresolvable relay yields an empty list (not an error), so the
 * caller simply gets fewer candidates. {@link SystemDnsResolver} is the live JDK-backed
 * implementation; a fake is injected for tests.
 */
public interface DnsResolver {

  /** The connectable addresses for {@code relay}; empty if it cannot be resolved. */
  List<PeerAddress> resolve(RelayAccessPoint relay);
}
