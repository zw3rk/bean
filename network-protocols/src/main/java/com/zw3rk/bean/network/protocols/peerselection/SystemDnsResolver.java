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
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Hashtable;
import java.util.List;
import javax.naming.NamingException;
import javax.naming.directory.Attribute;
import javax.naming.directory.Attributes;
import javax.naming.directory.InitialDirContext;

/**
 * The live {@link DnsResolver}, backed by the JDK: A/AAAA records via {@link
 * InetAddress#getAllByName} and SRV records via JNDI ({@code com.sun.jndi.dns.DnsContextFactory}).
 * All lookups are best-effort — any resolution failure yields an empty result rather than throwing,
 * so a stale or unreachable relay just drops out of the candidate set.
 *
 * <p>PS-5 (lode/audit-2026-06-19-network.md §6): each lookup is bounded by {@link
 * #DNS_TIMEOUT_MILLIS} so a slow/unresponsive DNS server cannot stall the selection loop, and the
 * number of addresses taken from one name is capped at {@link #MAX_RESOLVED_PER_NAME} so a
 * malicious answer with thousands of A/AAAA or SRV records cannot fan out without bound.
 */
public final class SystemDnsResolver implements DnsResolver {

  /**
   * TP-3: the SRV/JNDI inner timeout — tight (default 1000 ms, was 5000), tunable via {@code
   * -Dbean.dns.lookup.timeout.ms} (shared with the ledger-peer per-lookup wait). The A/AAAA path no
   * longer carries its own timeout — TP-2 collapsed the throwaway-virtual-thread wrapper, so {@code
   * getAllByName} runs on the caller's dedicated resolver thread, bounded by {@code
   * LedgerPeerDiscovery}'s {@code future.get}.
   */
  static final int DNS_TIMEOUT_MILLIS =
      (int) Math.max(1L, Long.getLong("bean.dns.lookup.timeout.ms", 1_000L));

  /** Cap on the addresses taken from a single name's A/AAAA answer or SRV-target fan-out. */
  static final int MAX_RESOLVED_PER_NAME = 16;

  @Override
  public List<PeerAddress> resolve(RelayAccessPoint relay) {
    // TP-2: the lookup runs DIRECTLY on the calling thread. The caller (LedgerPeerDiscovery) runs
    // this on a DEDICATED platform thread and bounds it with its own per-lookup future.get, so the
    // old throwaway-virtual-thread wrapper here is redundant — it only doubled the thread cost and,
    // because the native getAllByName cannot unmount a virtual thread, pinned a shared carrier.
    // Best-effort throughout: an unresolvable relay yields an empty list (never throws).
    return switch (relay) {
      case RelayAccessPoint.Address a -> List.of(a.peer());
      case RelayAccessPoint.Domain d -> resolveHost(d.name(), d.port());
      case RelayAccessPoint.SrvDomain s -> resolveSrv(s.name());
    };
  }

  /**
   * A/AAAA: up to {@link #MAX_RESOLVED_PER_NAME} resolved addresses of {@code host}, each with
   * {@code port}.
   */
  private static List<PeerAddress> resolveHost(String host, int port) {
    try {
      List<PeerAddress> out = new ArrayList<>();
      for (InetAddress addr : InetAddress.getAllByName(host)) {
        if (out.size() >= MAX_RESOLVED_PER_NAME) {
          break; // PS-5: bound the fan-out from a single (possibly malicious) DNS answer
        }
        out.add(PeerAddress.of(addr, port));
      }
      return out;
    } catch (UnknownHostException e) {
      return List.of();
    }
  }

  /**
   * SRV: look up the {@code _service._proto} {@code name}, then resolve each target's A/AAAA
   * records, pairing them with the port from the SRV record. SRV record format: {@code "priority
   * weight port target."}; we dial all targets (priority/weight ordering is the governor's pick
   * concern, not the resolver's).
   */
  private static List<PeerAddress> resolveSrv(String name) {
    try {
      Hashtable<String, String> env = new Hashtable<>();
      env.put("java.naming.factory.initial", "com.sun.jndi.dns.DnsContextFactory");
      // PS-5/TP-3: bound the SRV lookup so a slow DNS server cannot block — the caller's per-lookup
      // future.get (LedgerPeerDiscovery) is the outer backstop; these keep the JNDI call off the OS
      // default.
      env.put("com.sun.jndi.dns.timeout.initial", String.valueOf(DNS_TIMEOUT_MILLIS));
      env.put("com.sun.jndi.dns.timeout.retries", "1"); // TP-3: keep the SRV residue tight
      InitialDirContext ctx = new InitialDirContext(env);
      try {
        Attributes attrs = ctx.getAttributes(name, new String[] {"SRV"});
        Attribute srv = attrs.get("SRV");
        if (srv == null) {
          return List.of();
        }
        List<PeerAddress> out = new ArrayList<>();
        for (int i = 0; i < srv.size(); i++) {
          if (out.size() >= MAX_RESOLVED_PER_NAME) {
            break; // PS-5: cap total SRV-target fan-out from one answer
          }
          String[] parts = String.valueOf(srv.get(i)).trim().split("\\s+");
          if (parts.length != 4) {
            continue; // not "priority weight port target"
          }
          int port = Integer.parseInt(parts[2]);
          String target =
              parts[3].endsWith(".") ? parts[3].substring(0, parts[3].length() - 1) : parts[3];
          out.addAll(resolveHost(target, port));
        }
        // A single SRV target's resolveHost is capped, but several targets can together overshoot;
        // clamp the combined result to the per-name cap.
        return out.size() > MAX_RESOLVED_PER_NAME
            ? List.copyOf(out.subList(0, MAX_RESOLVED_PER_NAME))
            : out;
      } finally {
        ctx.close();
      }
    } catch (NamingException | RuntimeException e) {
      // RuntimeException covers NumberFormatException (bad SRV record) + any DNS-context failure.
      return List.of();
    }
  }
}
