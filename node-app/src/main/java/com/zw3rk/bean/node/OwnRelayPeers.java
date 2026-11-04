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
package com.zw3rk.bean.node;

import com.zw3rk.bean.ledger.conway.Relay;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * E53: the peer addresses ({@code host:port}) of this node's own relays, which echo our own chain
 * and so must never count as "the network holds our blocks" ({@link
 * ForgeSyncGate#classifyDrought}). Two sources, both already this node's identity elsewhere: the
 * configured {@code --relay} and {@code --relay-health} targets, and the relays our own pools
 * registered in the live ledger (the set the relay self-check probes and the ledger-peer sample
 * already excludes as a self-loop). A peer reaches the follow set by the string it was configured
 * or sampled with, so the match is on that string; an own relay listed under a different spelling
 * (another DNS name, or its resolved IP) is not recognised.
 */
final class OwnRelayPeers {

  private OwnRelayPeers() {}

  /**
   * The own-relay set, recomputed on each call (the caller reads it only when a drought is being
   * classified): {@code configured} plus every {@code host:port} relay of {@code ownPoolIds} from
   * {@code relaysOf}. An SRV relay carries no port and cannot be matched, so it is skipped.
   */
  static Supplier<Set<String>> supplier(
      Collection<String> configured,
      Set<String> ownPoolIds,
      Function<String, List<Relay>> relaysOf) {
    Set<String> fixed = Set.copyOf(configured);
    return () -> {
      if (ownPoolIds.isEmpty() || relaysOf == null) {
        return fixed;
      }
      Set<String> out = new LinkedHashSet<>(fixed);
      for (String pool : ownPoolIds) {
        List<Relay> relays = relaysOf.apply(pool);
        if (relays != null) {
          for (Relay r : relays) {
            String spec = hostPort(r);
            if (spec != null) {
              out.add(spec);
            }
          }
        }
      }
      return out;
    };
  }

  /** A registered relay as the {@code host:port} the follow dials, or null for an SRV relay. */
  static String hostPort(Relay relay) {
    return switch (relay) {
      case Relay.Host h -> h.dnsName() + ":" + h.port();
      case Relay.Address a -> {
        try {
          yield InetAddress.getByAddress(a.ip()).getHostAddress() + ":" + a.port();
        } catch (UnknownHostException e) {
          yield null; // not 4 or 16 bytes: never a decodable relay
        }
      }
      case Relay.Srv s -> null;
    };
  }
}
