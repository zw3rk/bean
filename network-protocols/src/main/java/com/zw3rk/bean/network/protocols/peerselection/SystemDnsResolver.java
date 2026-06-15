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
 */
public final class SystemDnsResolver implements DnsResolver {

  @Override
  public List<PeerAddress> resolve(RelayAccessPoint relay) {
    return switch (relay) {
      case RelayAccessPoint.Address a -> List.of(a.peer());
      case RelayAccessPoint.Domain d -> resolveHost(d.name(), d.port());
      case RelayAccessPoint.SrvDomain s -> resolveSrv(s.name());
    };
  }

  /** A/AAAA: every resolved address of {@code host}, each paired with {@code port}. */
  private static List<PeerAddress> resolveHost(String host, int port) {
    try {
      List<PeerAddress> out = new ArrayList<>();
      for (InetAddress addr : InetAddress.getAllByName(host)) {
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
      InitialDirContext ctx = new InitialDirContext(env);
      try {
        Attributes attrs = ctx.getAttributes(name, new String[] {"SRV"});
        Attribute srv = attrs.get("SRV");
        if (srv == null) {
          return List.of();
        }
        List<PeerAddress> out = new ArrayList<>();
        for (int i = 0; i < srv.size(); i++) {
          String[] parts = String.valueOf(srv.get(i)).trim().split("\\s+");
          if (parts.length != 4) {
            continue; // not "priority weight port target"
          }
          int port = Integer.parseInt(parts[2]);
          String target =
              parts[3].endsWith(".") ? parts[3].substring(0, parts[3].length() - 1) : parts[3];
          out.addAll(resolveHost(target, port));
        }
        return out;
      } finally {
        ctx.close();
      }
    } catch (NamingException | RuntimeException e) {
      // RuntimeException covers NumberFormatException (bad SRV record) + any DNS-context failure.
      return List.of();
    }
  }
}
