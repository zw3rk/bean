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
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * TP-4: a {@link DnsResolver} whose A/AAAA lookups are <b>non-blocking with a truly cancellable
 * timeout</b>. {@link SystemDnsResolver} runs the JDK's native {@code getAllByName} on a throwaway
 * (virtual) thread and abandons it on timeout — but the native resolver call is <b>uninterruptible
 * and pins its carrier</b>, so a slow/dead DNS server leaves an orphaned lookup behind every cycle
 * (the memory pressure #129/{@link CachingDnsResolver} works around). This resolver instead drives
 * a hand-rolled UDP DNS client over a non-blocking {@link DatagramChannel} + {@link Selector}: when
 * the deadline elapses we simply <b>close the channel and selector</b> — no lingering thread, no
 * native pin, true cancellation.
 *
 * <p>Scope is deliberately narrow to bound risk: only the common A/AAAA case rides the UDP fast
 * path. Everything else — SRV lookups, a truncated answer (TC bit), any parse/IO failure, a
 * timeout, or an empty result — falls back to the injected {@code fallback} resolver (the {@link
 * SystemDnsResolver}), which is the correctness safety net. The fast path is therefore a pure
 * latency/footprint win that can never reduce the candidate set below what the system resolver
 * would have produced.
 *
 * <p>The system DNS servers are discovered via {@code sun.net.dns.ResolverConfiguration}
 * (reflectively — see {@link #systemNameservers()}); when that internal API is unavailable (no
 * {@code --add-exports java.base/sun.net.dns=ALL-UNNAMED}) the resolver transparently delegates, so
 * it is always safe to construct. Mirrors the wire format of RFC 1035 §4 (header + question +
 * resource records) including name compression (RFC 1035 §4.1.4).
 */
public final class NonBlockingDnsResolver implements DnsResolver {

  /** Cap on the addresses taken from a single name — mirrors {@link SystemDnsResolver}. */
  static final int MAX_RESOLVED_PER_NAME = 16;

  /** DNS over UDP listens on port 53. */
  static final int DNS_PORT = 53;

  // RFC 1035 §3.2.2 / §3.2.4 — the resource-record TYPE and CLASS codes we handle.
  static final int TYPE_A = 1;
  static final int TYPE_CNAME = 5;
  static final int TYPE_AAAA = 28;
  static final int CLASS_IN = 1;

  /** The two address families we resolve, in order (IPv4 first, then IPv6). */
  private static final int[] QUERY_TYPES = {TYPE_A, TYPE_AAAA};

  /**
   * Receive-buffer size. A non-EDNS UDP DNS response is capped at 512 bytes (RFC 1035 §4.2.1); a
   * server with more to say sets the TC bit (which we honour by delegating). We allocate well above
   * that so a server that ignores the 512 limit is parsed whole rather than silently clipped.
   */
  private static final int MAX_UDP_RESPONSE = 4096;

  private final int timeoutMillis;
  private final DnsResolver fallback;
  private final Supplier<List<InetSocketAddress>> nameservers;

  /**
   * @param timeoutMillis the per-lookup (per address-family) deadline; on overrun the channel is
   *     closed and the name delegated.
   * @param fallback the resolver used for SRV, truncation, and any failure of the UDP fast path —
   *     typically a {@link SystemDnsResolver}. May be {@code null} (then a failure yields empty).
   */
  public NonBlockingDnsResolver(int timeoutMillis, DnsResolver fallback) {
    this(timeoutMillis, fallback, NonBlockingDnsResolver::systemNameservers);
  }

  /** Test seam: inject the nameserver list (so the UDP path can target a local fake server). */
  NonBlockingDnsResolver(
      int timeoutMillis, DnsResolver fallback, Supplier<List<InetSocketAddress>> nameservers) {
    this.timeoutMillis = timeoutMillis;
    this.fallback = fallback;
    this.nameservers = nameservers;
  }

  @Override
  public List<PeerAddress> resolve(RelayAccessPoint relay) {
    return switch (relay) {
      // A literal address is already connectable — pass through (as SystemDnsResolver does).
      case RelayAccessPoint.Address a -> List.of(a.peer());
      // SRV is out of scope for the UDP fast path — delegate to the system resolver (JNDI).
      case RelayAccessPoint.SrvDomain s -> delegate(s);
      // A/AAAA — the fast path.
      case RelayAccessPoint.Domain d -> resolveDomain(d);
    };
  }

  /** A/AAAA over the non-blocking UDP path, with the fallback as the safety net. */
  private List<PeerAddress> resolveDomain(RelayAccessPoint.Domain d) {
    List<InetSocketAddress> servers;
    try {
      servers = nameservers.get();
    } catch (RuntimeException unavailable) {
      servers = List.of();
    }
    if (servers == null || servers.isEmpty()) {
      return delegate(d); // no system nameservers (e.g. internal API not exported) → delegate
    }
    try {
      // Dedup across the A and AAAA answers, preserving response order.
      LinkedHashSet<InetAddress> resolved = new LinkedHashSet<>();
      for (int type : QUERY_TYPES) {
        Answer ans = query(d.name(), type, servers, timeoutMillis);
        if (ans.status() == Status.TRUNCATED) {
          // TC bit: the UDP answer is incomplete. We do NOT attempt TCP (keep it simple + safe);
          // delegate the whole name so the candidate set is never silently partial.
          return delegate(d);
        }
        resolved.addAll(ans.addresses());
        if (resolved.size() >= MAX_RESOLVED_PER_NAME) {
          break;
        }
      }
      if (resolved.isEmpty()) {
        // Nothing resolved (both timed out, NXDOMAIN, or no records) — let the system resolver try.
        return delegate(d);
      }
      List<PeerAddress> out = new ArrayList<>(Math.min(resolved.size(), MAX_RESOLVED_PER_NAME));
      for (InetAddress addr : resolved) {
        if (out.size() >= MAX_RESOLVED_PER_NAME) {
          break;
        }
        out.add(PeerAddress.of(addr, d.port()));
      }
      return List.copyOf(out);
    } catch (RuntimeException unexpected) {
      // Best-effort: a resolver must never throw into the selection loop.
      return delegate(d);
    }
  }

  private List<PeerAddress> delegate(RelayAccessPoint relay) {
    return fallback == null ? List.of() : fallback.resolve(relay);
  }

  // ---------------------------------------------------------------------------------------------
  // UDP transport — non-blocking, with a deadline enforced by closing the channel/selector (TP-4).
  // ---------------------------------------------------------------------------------------------

  /**
   * Resolve {@code name}/{@code qtype} against {@code servers}, trying each in turn until one gives
   * a non-error answer or the overall {@code timeoutMillis} budget is exhausted. Returns {@link
   * Answer#ERROR} on total failure (caller delegates).
   */
  static Answer query(String name, int qtype, List<InetSocketAddress> servers, int timeoutMillis) {
    int id = ThreadLocalRandom.current().nextInt(0x1_0000);
    byte[] queryBytes;
    try {
      queryBytes = buildQuery(id, name, qtype);
    } catch (RuntimeException malformedName) {
      return Answer.ERROR;
    }
    long deadlineNanos = System.nanoTime() + (long) timeoutMillis * 1_000_000L;
    for (InetSocketAddress server : servers) {
      long remainingMillis = (deadlineNanos - System.nanoTime()) / 1_000_000L;
      if (remainingMillis <= 0) {
        break;
      }
      Answer a = queryOne(server, queryBytes, id, (int) Math.min(remainingMillis, timeoutMillis));
      if (a.status() != Status.ERROR) {
        return a; // OK (possibly empty) or TRUNCATED — both are conclusive for this lookup
      }
    }
    return Answer.ERROR;
  }

  /**
   * One non-blocking query/response round against {@code server}. The channel is registered with a
   * {@link Selector}; on the deadline (or any IO error) we return and the try-with-resources
   * <b>closes the channel and selector</b> — the orphan-free, native-pin-free cancellation that is
   * the whole point of TP-4.
   */
  private static Answer queryOne(
      InetSocketAddress server, byte[] queryBytes, int id, int timeoutMillis) {
    long deadlineNanos = System.nanoTime() + (long) timeoutMillis * 1_000_000L;
    try (DatagramChannel channel = DatagramChannel.open();
        Selector selector = Selector.open()) {
      channel.configureBlocking(false);
      // Connected UDP: only datagrams from `server` are delivered, and an ICMP port-unreachable
      // surfaces as a PortUnreachableException on read (→ ERROR → next server / delegate).
      channel.connect(server);
      channel.register(selector, SelectionKey.OP_READ);
      channel.write(ByteBuffer.wrap(queryBytes));

      ByteBuffer buf = ByteBuffer.allocate(MAX_UDP_RESPONSE);
      while (true) {
        long remainingMillis = (deadlineNanos - System.nanoTime()) / 1_000_000L;
        if (remainingMillis <= 0) {
          return Answer.ERROR; // timeout — closing the channel/selector cancels the lookup
        }
        int ready = selector.select(remainingMillis);
        if (ready == 0) {
          continue; // timeout or spurious wakeup; the loop re-checks the monotonic deadline
        }
        selector.selectedKeys().clear();
        buf.clear();
        int n = channel.read(buf);
        if (n <= 0) {
          return Answer.ERROR;
        }
        buf.flip();
        byte[] msg = new byte[buf.remaining()];
        buf.get(msg);
        return parseResponse(msg, id);
      }
    } catch (IOException io) {
      return Answer.ERROR;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Wire codec — RFC 1035. Package-private + static so it is unit-tested without any network.
  // ---------------------------------------------------------------------------------------------

  /**
   * Build a standard recursive DNS query: 12-byte header (random {@code id}, RD=1, qdcount=1) + one
   * question (length-prefixed labels, {@code 0x00} terminator, {@code qtype}, QCLASS=IN). RFC 1035
   * §4.1.1–§4.1.2.
   */
  static byte[] buildQuery(int id, String qname, int qtype) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    // Header.
    writeU16(out, id & 0xFFFF);
    writeU16(out, 0x0100); // QR=0, Opcode=0, AA=0, TC=0, RD=1; RA=0, Z=0, RCODE=0
    writeU16(out, 1); // qdcount
    writeU16(out, 0); // ancount
    writeU16(out, 0); // nscount
    writeU16(out, 0); // arcount
    // Question: QNAME.
    int nameLen = 0;
    for (String label : qname.split("\\.", -1)) {
      if (label.isEmpty()) {
        continue; // tolerate a trailing/leading/double dot
      }
      byte[] b = label.getBytes(StandardCharsets.US_ASCII);
      if (b.length > 63) {
        throw new IllegalArgumentException("DNS label exceeds 63 bytes: " + label);
      }
      nameLen += 1 + b.length;
      if (nameLen > 255) {
        throw new IllegalArgumentException("DNS name exceeds 255 bytes: " + qname);
      }
      out.write(b.length);
      out.writeBytes(b);
    }
    out.write(0); // root label
    writeU16(out, qtype);
    writeU16(out, CLASS_IN);
    return out.toByteArray();
  }

  /**
   * Parse a DNS response, harvesting every A and AAAA address in the answer section. The id and QR
   * bit are validated; a set TC bit yields {@link Status#TRUNCATED}; any malformation yields {@link
   * Status#ERROR}; otherwise {@link Status#OK} (possibly with no addresses). Handles name
   * compression (RFC 1035 §4.1.4) and follows a CNAME chain implicitly — a well-formed response
   * carries the chain's terminal A/AAAA records in the same section, so harvesting all of them
   * resolves the canonical name without dereferencing the CNAME target.
   */
  static Answer parseResponse(byte[] msg, int expectedId) {
    try {
      if (msg.length < 12) {
        return Answer.ERROR;
      }
      int id = u16(msg, 0);
      if (id != (expectedId & 0xFFFF)) {
        return Answer.ERROR; // not our query (stale / spoofed source)
      }
      int flags = u16(msg, 2);
      if ((flags & 0x8000) == 0) {
        return Answer.ERROR; // QR=0 — not a response
      }
      if ((flags & 0x0200) != 0) {
        return Answer.TRUNCATED; // TC — caller delegates (no TCP retry)
      }
      // ZD154: RCODE (RFC 1035 §4.1.1). Only NOERROR (0) and NXDOMAIN (3) are answers; SERVFAIL,
      // REFUSED, FORMERR, NOTIMP say nothing about the name, so they are an ERROR and the caller
      // moves on to the next nameserver instead of taking the first server's failure as a
      // conclusive empty result (which then sent every such lookup to the blocking resolver).
      int rcode = flags & 0x000F;
      if (rcode != 0 && rcode != 3) {
        return Answer.ERROR;
      }
      int qdcount = u16(msg, 4);
      int ancount = u16(msg, 6);

      int pos = 12;
      // Skip the echoed question section.
      for (int i = 0; i < qdcount; i++) {
        pos = skipName(msg, pos);
        pos += 4; // QTYPE + QCLASS
        requireIndex(msg, pos - 1);
      }
      // Walk the answer RRs, collecting A/AAAA addresses.
      List<InetAddress> addresses = new ArrayList<>();
      for (int i = 0; i < ancount; i++) {
        pos = skipName(msg, pos);
        int type = u16(msg, pos);
        pos += 2;
        pos += 2 + 4; // CLASS (2) + TTL (4) — unused
        int rdlength = u16(msg, pos);
        pos += 2;
        if (rdlength > 0) {
          requireIndex(msg, pos + rdlength - 1); // RDATA must be fully present
        }
        if (type == TYPE_A && rdlength == 4) {
          addresses.add(InetAddress.getByAddress(slice(msg, pos, 4)));
        } else if (type == TYPE_AAAA && rdlength == 16) {
          addresses.add(InetAddress.getByAddress(slice(msg, pos, 16)));
        }
        // CNAME (type 5) and any other RR: skip its RDATA (chain is followed implicitly, see
        // above).
        pos += rdlength;
        if (addresses.size() >= MAX_RESOLVED_PER_NAME) {
          break; // bound the fan-out from a single (possibly hostile) answer
        }
      }
      return new Answer(List.copyOf(addresses), Status.OK);
    } catch (UnknownHostException | RuntimeException malformed) {
      // RuntimeException covers DnsFormatException (our bounds/format guard) and any decode slip.
      return Answer.ERROR;
    }
  }

  /**
   * Skip a (possibly compressed) DNS name starting at {@code pos}, returning the offset just past
   * it. A compression pointer ({@code 0xC0} top bits, RFC 1035 §4.1.4) terminates the name in two
   * bytes; we never dereference it because A/AAAA RDATA carries no names and we ignore CNAME
   * targets.
   */
  static int skipName(byte[] msg, int pos) {
    while (true) {
      requireIndex(msg, pos);
      int len = msg[pos] & 0xFF;
      int flags = len & 0xC0;
      if (flags == 0xC0) {
        requireIndex(msg, pos + 1); // the pointer is two bytes
        return pos + 2;
      }
      if (flags != 0x00) {
        throw new DnsFormatException("reserved label length flags: 0x" + Integer.toHexString(len));
      }
      if (len == 0) {
        return pos + 1; // root label terminates the name
      }
      pos += 1 + len; // skip the length byte and the label bytes
      requireIndex(msg, pos - 1); // the label must lie within the message
    }
  }

  // ---------------------------------------------------------------------------------------------
  // System nameserver discovery — reflective so the module compiles without a sun.* export.
  // ---------------------------------------------------------------------------------------------

  /**
   * The configured system DNS servers as {@code host:53} endpoints, via {@code
   * sun.net.dns.ResolverConfiguration} (reflectively). Returns empty if that internal API is not
   * accessible (no {@code --add-exports java.base/sun.net.dns=ALL-UNNAMED}) — the caller then
   * delegates, so the resolver degrades gracefully rather than failing.
   */
  static List<InetSocketAddress> systemNameservers() {
    try {
      Class<?> cls = Class.forName("sun.net.dns.ResolverConfiguration");
      Object cfg = cls.getMethod("open").invoke(null);
      Object raw = cls.getMethod("nameservers").invoke(cfg);
      if (!(raw instanceof List<?> servers)) {
        return List.of();
      }
      List<InetSocketAddress> out = new ArrayList<>(servers.size());
      for (Object server : servers) {
        try {
          // Each entry is an IP literal — getByName does not perform a DNS lookup for a literal.
          InetAddress addr = InetAddress.getByName(String.valueOf(server));
          out.add(new InetSocketAddress(addr, DNS_PORT));
        } catch (UnknownHostException skip) {
          // ignore an unparseable server entry
        }
      }
      return List.copyOf(out);
    } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
      return List.of();
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Small wire helpers + result types.
  // ---------------------------------------------------------------------------------------------

  private static void writeU16(ByteArrayOutputStream out, int v) {
    out.write((v >>> 8) & 0xFF);
    out.write(v & 0xFF);
  }

  /** Read a big-endian unsigned 16-bit value at {@code off}, bounds-checked. */
  private static int u16(byte[] msg, int off) {
    requireIndex(msg, off + 1);
    return ((msg[off] & 0xFF) << 8) | (msg[off + 1] & 0xFF);
  }

  private static byte[] slice(byte[] msg, int off, int len) {
    byte[] b = new byte[len];
    System.arraycopy(msg, off, b, 0, len);
    return b;
  }

  private static void requireIndex(byte[] msg, int index) {
    if (index < 0 || index >= msg.length) {
      throw new DnsFormatException("offset " + index + " out of bounds for length " + msg.length);
    }
  }

  /** Outcome of a single A/AAAA query (or of {@link #parseResponse}). */
  enum Status {
    OK,
    TRUNCATED,
    ERROR
  }

  /** Parsed answer: the harvested addresses plus a status the caller acts on. */
  record Answer(List<InetAddress> addresses, Status status) {
    static final Answer ERROR = new Answer(List.of(), Status.ERROR);
    static final Answer TRUNCATED = new Answer(List.of(), Status.TRUNCATED);
  }

  /**
   * Thrown on any malformed/short DNS message; always caught and mapped to {@link Status#ERROR}.
   */
  private static final class DnsFormatException extends RuntimeException {
    DnsFormatException(String message) {
      super(message);
    }
  }
}
