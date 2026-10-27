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
package com.zw3rk.bean.network.protocols.relay;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PushbackInputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * The <a href="https://www.haproxy.org/download/1.8/doc/proxy-protocol.txt">HAProxy PROXY
 * protocol</a> header a load balancer prepends to a forwarded TCP connection so the terminating
 * server can recover the <b>real client endpoint</b> — otherwise lost because the balancer is the
 * TCP source. On a load-balanced relay fan-out, an external pool reaching the balancer's shared
 * address is forwarded from a private-network address, so without this header it is
 * indistinguishable from the relay's own private-network siblings (that is the whole #89 blind
 * spot).
 *
 * <p>This is the <b>accept-side reader</b>: it consumes <em>exactly</em> the header bytes off the
 * socket stream (never over-reading into the mux frames that follow) and yields the source
 * endpoint. It supports both wire formats a balancer may emit:
 *
 * <ul>
 *   <li><b>v1</b> — the human-readable line {@code "PROXY TCP4 <src> <dst> <sport> <dport>\r\n"}
 *       (or {@code TCP6}); the common default format.
 *   <li><b>v2</b> — the 16-byte binary header + address block.
 * </ul>
 *
 * <p><b>Detection + fallback (the mixed-listener reality).</b> The relay's fan-out listener
 * receives <em>both</em> proxied external peers (through the balancer, header present) and direct
 * private-network siblings / loopback tunnel peers (bypassing the balancer, <em>no</em> header).
 * {@link #parse} peeks the leading bytes: if they carry a PROXY signature it parses it (a
 * malformed/truncated body ⇒ {@link ProxyProtocolException}, which the relay rejects); if they
 * carry no signature it pushes the peeked bytes back and returns {@link Absent} so the caller falls
 * back to the raw socket address — leaving the sibling and loopback paths working unchanged. A
 * {@code PROXY UNKNOWN} / v2 {@code LOCAL} header (a balancer health check) is a valid header with
 * no client endpoint ⇒ {@link Local}, likewise handled by socket-address fallback.
 *
 * <p>Idiomatic Java: {@link #parse} returns a sealed result the caller matches exhaustively; there
 * is no mutable state and the reader is a pure function of the stream prefix.
 */
public sealed interface ProxyProtocolHeader
    permits ProxyProtocolHeader.Proxied, ProxyProtocolHeader.Local, ProxyProtocolHeader.Absent {

  /** A valid PROXY header carrying the real client (source) and server (dest) endpoints. */
  record Proxied(InetAddress source, int sourcePort, InetAddress dest, int destPort)
      implements ProxyProtocolHeader {}

  /**
   * A valid PROXY header with no usable client endpoint — v1 {@code UNKNOWN} or v2 {@code LOCAL} (a
   * health check, or a connection the proxy itself originated). The caller keeps the socket
   * address.
   */
  record Local() implements ProxyProtocolHeader {}

  /**
   * No PROXY signature was present on the stream — a direct (un-proxied) connection: a
   * private-network sibling, the loopback tunnel, or a test peer. The peeked bytes have been pushed
   * back, so the caller can proceed to the mux handshake and keep the socket address.
   */
  record Absent() implements ProxyProtocolHeader {}

  /** The v2 binary signature (12 bytes): {@code \r\n\r\n\0\r\nQUIT\n}. */
  byte[] V2_SIGNATURE = {0x0D, 0x0A, 0x0D, 0x0A, 0x00, 0x0D, 0x0A, 0x51, 0x55, 0x49, 0x54, 0x0A};

  /** The v1 line prefix ({@code "PROXY "}). Every v1 header begins with these 6 bytes. */
  byte[] V1_PREFIX = "PROXY ".getBytes(StandardCharsets.US_ASCII);

  /**
   * The v1 spec's hard cap on the header line length including the terminating CRLF (a well-formed
   * v1 line never exceeds this; reading past it without a CRLF is a malformed/oversized header).
   */
  int V1_MAX_LEN = 108;

  /** Bytes peeked to disambiguate v1/v2/absent — the v2 signature length. */
  int PEEK_BYTES = 12;

  /**
   * BEAN-AR2-20260818-16 — the largest v2 {@code len} (address block <em>plus</em> any TLV vector)
   * this reader will accept.
   *
   * <p>The field is a {@code u16}, so a sender may declare 65 535 bytes; the spec explicitly
   * permits a receiver to refuse a header larger than it supports. Refusing on the declared value,
   * before the read, is what stops the whole class: a header declaring 65 535 bytes and dribbled
   * one byte per read window holds a pre-auth connection slot for roughly 7.5 days, and on a
   * listener whose per-IP cap is waived (the separate {@code forwardedInbound} flag, or loopback —
   * <em>not</em> {@code expectProxyHeader}, as this note used to claim) one source can hold the
   * whole surface. Since N-PXSPOOF the header is read only from a trusted forwarder ({@code
   * RelayServer.proxyTrustedSources}), which narrows who can reach this parser at all — but the cap
   * stands on its own: a trusted forwarder is trusted to name its clients, not to be well-behaved.
   *
   * <p>The cap is deliberately <b>not</b> the bare family size (AF_INET 12, AF_INET6 36), which is
   * what a first reading of the finding suggests. {@code len} covers the address block plus any TLV
   * vector, and real balancers emit them — AWS NLB's VPC-endpoint TLV, HAProxy's {@code CRC32C} /
   * {@code UNIQUE_ID} / SSL TLVs. Capping at the family size would refuse a conforming sender,
   * which is the more expensive of the two failures: it would silently break every peer behind such
   * a balancer. 1 KiB is ~28x the largest address block and far above any real TLV set, while
   * leaving the adversary a 64x smaller lever even before the deadline below applies.
   */
  int V2_MAX_LEN = 1024;

  /**
   * Read a PROXY protocol header off {@code in}, consuming exactly the header bytes (and only
   * those) so the caller may continue reading the mux frames that follow from the same stream.
   *
   * <p>Unbounded in wall-clock time: prefer {@link #parse(PushbackInputStream, long)} on any
   * untrusted accept path, where the header must share the connection's total pre-handshake budget.
   *
   * <p>{@code in} must be a {@link PushbackInputStream} with an unread buffer of at least {@link
   * #PEEK_BYTES}, because the {@linkplain Absent no-signature} path pushes the peeked prefix back.
   *
   * @return {@link Proxied} with the real client endpoint, {@link Local} for a header with no
   *     endpoint (UNKNOWN/LOCAL), or {@link Absent} when the stream is not proxied
   * @throws ProxyProtocolException if a PROXY signature is present but the header is malformed or
   *     truncated (the caller rejects the connection)
   * @throws IOException on an underlying stream error
   */
  static ProxyProtocolHeader parse(PushbackInputStream in) throws IOException {
    return parse(in, 0L);
  }

  /**
   * As {@link #parse(PushbackInputStream)}, bounded by a <b>total</b> wall-clock budget
   * (BEAN-AR2-20260818-16). A non-positive {@code timeoutNanos} means no deadline.
   *
   * <p>A per-read socket timeout cannot bound this: any read returning ≥ 1 byte restarts it, so a
   * sender dribbling one byte per window never trips it while holding a pre-auth connection slot.
   * The budget is therefore checked before every read of the header. That check cannot end a read
   * that is already blocked: a sender that stops mid-header holds it until the per-read timeout,
   * and a dribbler is cut up to one read window late. A caller that owns the socket closes it at
   * the budget to end such a read ({@code RelayServer.parseProxyHeaderWithin},
   * PROXY-HEADER-INTERRUPTIBLE).
   *
   * <p><b>What the sender owes.</b> The PROXY header is the balancer's own preamble: it is written
   * in full before the balancer forwards a single client byte, so there is no state in which a
   * conforming sender pauses inside it. Bounding it disconnects nobody who is behaving.
   *
   * @throws ProxyProtocolException if the header is malformed, over-long, or not complete within
   *     {@code timeoutNanos}
   */
  static ProxyProtocolHeader parse(PushbackInputStream in, long timeoutNanos) throws IOException {
    boolean bounded = timeoutNanos > 0;
    long deadline = bounded ? System.nanoTime() + timeoutNanos : 0L;
    byte[] head = new byte[PEEK_BYTES];
    int n = read(in, head, 0, head.length, deadline, bounded);
    if (n < head.length) {
      // Fewer bytes than any valid PROXY header (v1 ≥ 15, v2 ≥ 16). Not proxied — push back + bail.
      if (n > 0) {
        in.unread(head, 0, n);
      }
      return new Absent();
    }
    if (Arrays.equals(head, V2_SIGNATURE)) {
      return parseV2(in, deadline, bounded);
    }
    if (startsWith(head, V1_PREFIX)) {
      return parseV1(in, head, deadline, bounded);
    }
    // Neither signature: a direct (un-proxied) connection. Push the prefix back so the mux sees it.
    in.unread(head, 0, head.length);
    return new Absent();
  }

  /**
   * Read exactly {@code len} bytes, re-checking the total budget before each read, and returning
   * short only on EOF (so the callers' truncation verdicts are unchanged). The deadline comparison
   * is {@code now - deadline >= 0}, which is correct across the whole {@code nanoTime} range.
   */
  private static int read(
      PushbackInputStream in, byte[] buf, int off, int len, long deadline, boolean bounded)
      throws IOException {
    int read = 0;
    while (read < len) {
      expire(deadline, bounded, read, len);
      int step = in.read(buf, off + read, len - read);
      if (step < 0) {
        return read; // EOF — the caller decides whether that is "absent" or "truncated"
      }
      read += step;
    }
    return read;
  }

  /** One byte, budget re-checked first — the v1 line's read-to-CRLF loop. */
  private static int read(PushbackInputStream in, long deadline, boolean bounded)
      throws IOException {
    expire(deadline, bounded, 0, 1);
    return in.read();
  }

  private static void expire(long deadline, boolean bounded, int have, int want)
      throws ProxyProtocolException {
    if (bounded && System.nanoTime() - deadline >= 0) {
      throw new ProxyProtocolException(
          "PROXY header not complete within the connection deadline ("
              + have
              + " of "
              + want
              + " bytes)");
    }
  }

  /** Parse a v1 text line given the already-consumed {@code head} prefix (its first 12 bytes). */
  private static ProxyProtocolHeader parseV1(
      PushbackInputStream in, byte[] head, long deadline, boolean bounded) throws IOException {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    buf.write(head, 0, head.length);
    // Read to the terminating LF; the byte before it must be CR. The shortest valid v1 line
    // ("PROXY UNKNOWN\r\n" = 15 bytes) is longer than the 12-byte prefix, so the CRLF always lies
    // beyond `head` — we never over-read into the following mux frames.
    while (true) {
      int b = read(in, deadline, bounded);
      if (b < 0) {
        throw new ProxyProtocolException("truncated PROXY v1 header (EOF before CRLF)");
      }
      buf.write(b);
      if (buf.size() > V1_MAX_LEN) {
        throw new ProxyProtocolException("PROXY v1 header exceeds " + V1_MAX_LEN + " bytes");
      }
      if (b == '\n') {
        break;
      }
    }
    byte[] all = buf.toByteArray();
    int size = all.length;
    if (size < 2 || all[size - 2] != '\r') {
      throw new ProxyProtocolException("PROXY v1 header LF not preceded by CR");
    }
    return parseV1Line(new String(all, 0, size - 2, StandardCharsets.US_ASCII));
  }

  /** Parse the v1 line body (without the trailing CRLF), e.g. {@code "PROXY TCP4 a b p q"}. */
  private static ProxyProtocolHeader parseV1Line(String line) throws ProxyProtocolException {
    String[] t = line.split(" ");
    if (t.length < 2 || !t[0].equals("PROXY")) {
      throw new ProxyProtocolException("malformed PROXY v1 line: " + line);
    }
    String proto = t[1];
    if (proto.equals("UNKNOWN")) {
      // The sender could not determine the endpoints (or is the proxy itself). Valid, no address.
      return new Local();
    }
    boolean v4 = proto.equals("TCP4");
    boolean v6 = proto.equals("TCP6");
    if (!v4 && !v6) {
      throw new ProxyProtocolException("unsupported PROXY v1 protocol: " + proto);
    }
    if (t.length != 6) {
      throw new ProxyProtocolException("PROXY v1 " + proto + " needs 6 fields, got " + t.length);
    }
    InetAddress src = v4 ? parseIpv4(t[2]) : parseIpv6(t[2]);
    InetAddress dst = v4 ? parseIpv4(t[3]) : parseIpv6(t[3]);
    return new Proxied(src, parsePort(t[4]), dst, parsePort(t[5]));
  }

  /** Parse a v2 binary header; the 12-byte signature has already been consumed. */
  private static ProxyProtocolHeader parseV2(PushbackInputStream in, long deadline, boolean bounded)
      throws IOException {
    byte[] meta = new byte[4]; // ver+cmd, family+transport, len(hi), len(lo)
    if (read(in, meta, 0, 4, deadline, bounded) < 4) {
      throw new ProxyProtocolException("truncated PROXY v2 header (meta)");
    }
    int verCmd = meta[0] & 0xFF;
    int famProto = meta[1] & 0xFF;
    int len = ((meta[2] & 0xFF) << 8) | (meta[3] & 0xFF);
    if ((verCmd & 0xF0) != 0x20) {
      throw new ProxyProtocolException(
          "unsupported PROXY version (want v2): 0x" + Integer.toHexString(verCmd));
    }
    // BEAN-AR2-20260818-16: judge the DECLARED length before allocating or reading it. Past this
    // point every byte the sender owes us is one we have agreed to wait for.
    if (len > V2_MAX_LEN) {
      throw new ProxyProtocolException(
          "PROXY v2 declares a "
              + len
              + "-byte address block, over the "
              + V2_MAX_LEN
              + "-byte cap");
    }
    byte[] addr = new byte[len];
    if (read(in, addr, 0, len, deadline, bounded) < len) {
      throw new ProxyProtocolException("truncated PROXY v2 address block");
    }
    int cmd = verCmd & 0x0F; // 0x0 = LOCAL, 0x1 = PROXY
    if (cmd == 0x0) {
      return new Local(); // LOCAL: proxy-originated (health check) — address block ignored
    }
    if (cmd != 0x1) {
      throw new ProxyProtocolException("unknown PROXY v2 command: 0x" + Integer.toHexString(cmd));
    }
    int family = (famProto & 0xF0) >> 4; // 0x1 = AF_INET, 0x2 = AF_INET6
    return switch (family) {
      case 0x1 -> {
        if (len < 12) {
          throw new ProxyProtocolException("PROXY v2 AF_INET block too short: " + len);
        }
        yield new Proxied(addrOf(addr, 0, 4), port(addr, 8), addrOf(addr, 4, 4), port(addr, 10));
      }
      case 0x2 -> {
        if (len < 36) {
          throw new ProxyProtocolException("PROXY v2 AF_INET6 block too short: " + len);
        }
        yield new Proxied(
            addrOf(addr, 0, 16), port(addr, 32), addrOf(addr, 16, 16), port(addr, 34));
      }
      // AF_UNSPEC / AF_UNIX: no IP endpoint we can use — treat as LOCAL (socket-address fallback).
      default -> new Local();
    };
  }

  private static InetAddress addrOf(byte[] b, int off, int n) throws IOException {
    return InetAddress.getByAddress(Arrays.copyOfRange(b, off, off + n)); // raw bytes: never DNS
  }

  private static int port(byte[] b, int off) {
    return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
  }

  private static int parsePort(String s) throws ProxyProtocolException {
    int p;
    try {
      p = Integer.parseInt(s);
    } catch (NumberFormatException e) {
      throw new ProxyProtocolException("malformed PROXY port: " + s);
    }
    if (p < 0 || p > 65535) {
      throw new ProxyProtocolException("PROXY port out of range: " + p);
    }
    return p;
  }

  /** Parse a strict dotted-quad IPv4 literal (never a hostname — no DNS). */
  private static InetAddress parseIpv4(String s) throws ProxyProtocolException {
    String[] o = s.split("\\.");
    if (o.length != 4) {
      throw new ProxyProtocolException("malformed IPv4 literal: " + s);
    }
    byte[] b = new byte[4];
    for (int i = 0; i < 4; i++) {
      int v;
      try {
        v = Integer.parseInt(o[i]);
      } catch (NumberFormatException e) {
        throw new ProxyProtocolException("malformed IPv4 octet: " + s);
      }
      if (v < 0 || v > 255) {
        throw new ProxyProtocolException("IPv4 octet out of range: " + s);
      }
      b[i] = (byte) v;
    }
    try {
      return InetAddress.getByAddress(b);
    } catch (IOException e) {
      throw new ProxyProtocolException("invalid IPv4 literal: " + s);
    }
  }

  /**
   * Parse an IPv6 literal. The input is character-gated to {@code [0-9a-fA-F:.]} before {@link
   * InetAddress#getByName} so a hostname (which would trigger a blocking DNS lookup) is rejected —
   * a literal of only hex/colon/dot resolves locally.
   */
  private static InetAddress parseIpv6(String s) throws ProxyProtocolException {
    if (s.isEmpty() || s.indexOf(':') < 0) {
      throw new ProxyProtocolException("malformed IPv6 literal: " + s);
    }
    // OpenJDK's InetAddress.getByName only takes its local IPv6-literal path when the first
    // character is a hex digit or ':'; any other leading character (e.g. ".::1") falls through to
    // Inet6AddressImpl.lookupAllHostAddr — a blocking native getaddrinfo DNS lookup on the accept
    // thread. Gate the first character so only literals reach it (never a hostname).
    char first = s.charAt(0);
    boolean firstOk =
        (first >= '0' && first <= '9')
            || (first >= 'a' && first <= 'f')
            || (first >= 'A' && first <= 'F')
            || first == ':';
    if (!firstOk) {
      throw new ProxyProtocolException("non-literal IPv6 address: " + s);
    }
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      boolean ok =
          (c >= '0' && c <= '9')
              || (c >= 'a' && c <= 'f')
              || (c >= 'A' && c <= 'F')
              || c == ':'
              || c == '.';
      if (!ok) {
        throw new ProxyProtocolException("non-literal IPv6 address: " + s);
      }
    }
    try {
      InetAddress a = InetAddress.getByName(s); // literal-only input ⇒ no DNS
      if (!(a instanceof java.net.Inet6Address)) {
        throw new ProxyProtocolException("PROXY TCP6 with a non-IPv6 address: " + s);
      }
      return a;
    } catch (IOException e) {
      throw new ProxyProtocolException("invalid IPv6 literal: " + s);
    }
  }

  private static boolean startsWith(byte[] head, byte[] prefix) {
    if (head.length < prefix.length) {
      return false;
    }
    for (int i = 0; i < prefix.length; i++) {
      if (head[i] != prefix[i]) {
        return false;
      }
    }
    return true;
  }
}
