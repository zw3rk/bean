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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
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

  /** Per-lookup deadline — ~ouroboros-network's {@code policyFindPublicRootTimeout} (5 s). */
  static final int DNS_TIMEOUT_MILLIS = 5_000;

  /** Cap on the addresses taken from a single name's A/AAAA answer or SRV-target fan-out. */
  static final int MAX_RESOLVED_PER_NAME = 16;

  @Override
  public List<PeerAddress> resolve(RelayAccessPoint relay) {
    return switch (relay) {
      case RelayAccessPoint.Address a -> List.of(a.peer());
      case RelayAccessPoint.Domain d -> withTimeout(() -> resolveHost(d.name(), d.port()));
      case RelayAccessPoint.SrvDomain s -> withTimeout(() -> resolveSrv(s.name()));
    };
  }

  static List<PeerAddress> withTimeout(Supplier<List<PeerAddress>> resolution) {
    return withTimeout(resolution, DNS_TIMEOUT_MILLIS);
  }

  /**
   * Run {@code resolution} on a throwaway virtual thread bounded by {@code timeoutMillis}; on
   * timeout / interrupt / error yield empty (best-effort, as the rest of this resolver does), so a
   * hung resolver cannot stall the caller (PS-5). The orphaned lookup (blocked in the native
   * resolver, which cannot be interrupted) is itself bounded by the OS resolver timeout and is
   * harmless — the caller has already moved on with fewer candidates.
   */
  static List<PeerAddress> withTimeout(Supplier<List<PeerAddress>> resolution, int timeoutMillis) {
    CompletableFuture<List<PeerAddress>> future =
        CompletableFuture.supplyAsync(resolution, r -> Thread.ofVirtual().start(r));
    try {
      return future.get(timeoutMillis, TimeUnit.MILLISECONDS);
    } catch (TimeoutException | ExecutionException slowOrFailed) {
      future.cancel(true);
      return List.of();
    } catch (InterruptedException interrupted) {
      future.cancel(true);
      Thread.currentThread().interrupt();
      return List.of();
    }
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
      // PS-5: bound the SRV lookup itself so a slow DNS server cannot block (the withTimeout
      // wrapper
      // is the outer backstop; these keep the JNDI call from sitting on the OS default).
      env.put("com.sun.jndi.dns.timeout.initial", String.valueOf(DNS_TIMEOUT_MILLIS));
      env.put("com.sun.jndi.dns.timeout.retries", "2");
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
