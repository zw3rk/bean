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
package com.zw3rk.bean.node.mithril;

import com.zw3rk.bean.node.mithril.MithrilFetchPolicy.ValidatedFetch;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * The production {@link PinnedTransport}: TLS over a socket dialled to the validated address
 * literally, with HTTP/1.1 spoken directly (CON-19, CON-21).
 *
 * <p>Why not {@link javax.net.ssl.HttpsURLConnection} on an IP-literal URL: the JDK forbids
 * overriding the {@code Host} header (a restricted header), so a literal dial would send {@code
 * Host: <ip>} and CDNs doing Host-based virtual hosting would misroute; and its built-in spoof
 * check authenticates the URL host (the literal), not our hostname. Here the TCP dial goes to the
 * checked IP — the JVM never re-resolves the host, so a low-TTL DNS flip between the policy check
 * and the connect cannot steer the socket — while everything authentication-relevant still names
 * the original host: SNI carries it, {@code Host} names it, and {@link #verifyPeer} matches the
 * peer certificate against it.
 *
 * <p>HTTP support is deliberately minimal ({@code GET}, {@code Connection: close}, {@code
 * Content-Length} / {@code chunked} / close-delimited bodies) and fail-closed (bounded headers,
 * strict framing). Redirects are never followed here: the caller re-validates each hop against
 * {@link MithrilFetchPolicy} and opens it pinned in turn.
 *
 * <p>If the operator configured an egress proxy for the URI (a trusted-path choice), the fetch goes
 * through it on the stock path instead — pinning cannot survive a proxy that dials by name, and the
 * proxy is the operator's explicit egress.
 */
public final class PinnedHttpsTransport implements PinnedTransport {

  /** Response head cap: status line + headers must fit in 128 KiB (CON-21). */
  static final int MAX_HEAD_BYTES = 128 * 1024;

  /** At most 100 header lines (CON-21). */
  static final int MAX_HEAD_LINES = 100;

  /**
   * STO3-1: at most 8 {@code 1xx} interim responses per response head. Without a cap a hostile
   * endpoint streams endless {@code 100 Continue} / {@code 103 Early Hints} blocks and holds the
   * bootstrap/download thread in {@link #readHead} forever, each block resetting the per-block
   * budget.
   */
  static final int MAX_INTERIM_RESPONSES = 8;

  private final SSLSocketFactory sslSockets;

  /** Production: the default TLS trust (the JVM's CA set). */
  public PinnedHttpsTransport() {
    this((SSLSocketFactory) SSLSocketFactory.getDefault());
  }

  /** Tests: custom trust (a local TLS server) while keeping the pinning behaviour identical. */
  public PinnedHttpsTransport(SSLSocketFactory sslSockets) {
    this.sslSockets = sslSockets;
  }

  @Override
  public Response open(
      ValidatedFetch target, InetAddress dial, Duration connectTimeout, Duration readTimeout)
      throws IOException {
    Proxy proxy = proxyFor(target);
    if (proxy != Proxy.NO_PROXY) {
      return openViaProxy(target, proxy, connectTimeout, readTimeout);
    }
    int connectMillis = millis(connectTimeout);
    int readMillis = millis(readTimeout);
    SSLSocket socket = (SSLSocket) sniSockets(sslSockets, target.host()).createSocket();
    try {
      socket.connect(new InetSocketAddress(dial, target.port()), connectMillis);
      socket.setSoTimeout(readMillis);
      socket.startHandshake();
      if (!verifyPeer(target.host(), socket.getSession())) {
        throw new IOException(
            "Mithril peer certificate does not authenticate '"
                + target.host()
                + "' (pinned dial "
                + dial.getHostAddress()
                + ")");
      }
      writeRequest(socket.getOutputStream(), target);
      RawResponse raw = readHead(socket.getInputStream());
      InputStream framed = frameBody(raw, socket.getInputStream());
      InputStream body = new CloseHook(framed, () -> closeQuietly(socket));
      return new Response(raw.status, raw.headers, body);
    } catch (IOException | RuntimeException e) {
      // ZD197: a close failure is suppressed into the primary connect/TLS failure on every path,
      // never allowed to replace it.
      try {
        socket.close();
      } catch (IOException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw e;
    }
  }

  private static int millis(Duration timeout) {
    return (int) Math.min(Math.max(timeout.toMillis(), 1L), Integer.MAX_VALUE);
  }

  /** The operator's egress proxy for the URI, or {@link Proxy#NO_PROXY} for a direct dial. */
  static Proxy proxyFor(ValidatedFetch target) throws IOException {
    try {
      ProxySelector selector = ProxySelector.getDefault();
      if (selector == null) {
        return Proxy.NO_PROXY;
      }
      for (Proxy proxy : selector.select(target.uri())) {
        if (proxy != null && proxy.type() != Proxy.Type.DIRECT && proxy.address() != null) {
          return proxy;
        }
      }
    } catch (RuntimeException selectorFailed) {
      // ZD198: fail closed. A direct dial would silently bypass the operator's egress proxy.
      throw new IOException(
          "the proxy selector failed for " + target.uri() + "; refusing an unproxied dial",
          selectorFailed);
    }
    return Proxy.NO_PROXY;
  }

  /** Stock HTTPS through the operator's proxy (validation still ran per hop; see class doc). */
  private Response openViaProxy(
      ValidatedFetch target, Proxy proxy, Duration connectTimeout, Duration readTimeout)
      throws IOException {
    javax.net.ssl.HttpsURLConnection connection =
        (javax.net.ssl.HttpsURLConnection) target.uri().toURL().openConnection(proxy);
    connection.setInstanceFollowRedirects(false);
    connection.setConnectTimeout(millis(connectTimeout));
    connection.setReadTimeout(millis(readTimeout));
    connection.setRequestMethod("GET");
    int status = connection.getResponseCode();
    InputStream body = status == 200 ? connection.getInputStream() : errorBodyOrEmpty(connection);
    InputStream releasing = new CloseHook(body, connection::disconnect);
    return new Response(status, connection.getHeaderFields(), releasing);
  }

  private static InputStream errorBodyOrEmpty(javax.net.ssl.HttpsURLConnection connection) {
    InputStream error = connection.getErrorStream();
    return error != null ? error : InputStream.nullInputStream();
  }

  /** An {@link InputStream} that also runs {@code onClose} when closed. */
  static final class CloseHook extends InputStream {
    private final InputStream body;
    private final Runnable onClose;

    CloseHook(InputStream body, Runnable onClose) {
      this.body = body;
      this.onClose = onClose;
    }

    @Override
    public int read() throws IOException {
      return body.read();
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      return body.read(b, off, len);
    }

    @Override
    public void close() throws IOException {
      try {
        body.close();
      } finally {
        onClose.run();
      }
    }
  }

  private static void closeQuietly(SSLSocket socket) {
    try {
      socket.close();
    } catch (IOException ignored) {
      // Closing: the body is done; nothing to report.
    }
  }

  // --- HTTP/1.1 ---------------------------------------------------------------------------------

  private static void writeRequest(OutputStream out, ValidatedFetch target) throws IOException {
    String file = target.uri().getRawPath();
    if (file == null || file.isEmpty()) {
      file = "/";
    }
    if (target.uri().getRawQuery() != null) {
      file = file + "?" + target.uri().getRawQuery();
    }
    String head =
        "GET "
            + file
            + " HTTP/1.1\r\nHost: "
            + hostHeader(target)
            + "\r\nConnection: close\r\nUser-Agent: cardano-bean-mithril\r\n\r\n";
    out.write(head.getBytes(StandardCharsets.US_ASCII));
    out.flush();
  }

  /** The Host header for the original host (with an explicit port only when non-default). */
  static String hostHeader(ValidatedFetch target) {
    if (target.port() == 443) {
      return target.host();
    }
    return target.host() + ":" + target.port();
  }

  /** A parsed response head: the status code and the headers (names in received case). */
  static final class RawResponse {
    final int status;
    final Map<String, List<String>> headers;

    RawResponse(int status, Map<String, List<String>> headers) {
      this.status = status;
      this.headers = headers;
    }
  }

  /**
   * Read the status line + headers (1xx interim responses skipped), bounded by {@link
   * #MAX_HEAD_BYTES} / {@link #MAX_HEAD_LINES} per block. STO3-1: the interim blocks additionally
   * share one cumulative byte/line budget and at most {@link #MAX_INTERIM_RESPONSES} of them are
   * skipped — otherwise each interim resets the per-block counters and a hostile endpoint parses
   * headers without bound. The final response keeps its own fresh per-block budget, so legitimate
   * traffic is unaffected. Returns with the stream positioned at the body.
   */
  static RawResponse readHead(InputStream in) throws IOException {
    int interimResponses = 0;
    int interimBytes = 0;
    int interimLines = 0;
    while (true) {
      String statusLine = readLine(in, MAX_HEAD_BYTES);
      if (statusLine == null) {
        throw new EOFException("Mithril response ended before a status line");
      }
      int status = parseStatus(statusLine);
      CountedHeaders headers = readHeadersCounted(in);
      if (status >= 100 && status <= 199) {
        interimResponses++;
        interimBytes += statusLine.length() + 2 + headers.bytes();
        interimLines += 1 + headers.lines();
        if (interimResponses > MAX_INTERIM_RESPONSES
            || interimBytes > MAX_HEAD_BYTES
            || interimLines > MAX_HEAD_LINES) {
          throw new IOException(
              "Mithril interim responses exceed the head budget ("
                  + interimResponses
                  + " interim, "
                  + interimBytes
                  + " bytes, "
                  + interimLines
                  + " lines) — refusing");
        }
        continue; // interim: skip to the final response
      }
      return new RawResponse(status, headers.headers());
    }
  }

  static int parseStatus(String statusLine) throws IOException {
    // "HTTP/1.1 200 OK"
    String[] parts = statusLine.split(" ", 3);
    if (parts.length < 2 || !parts[0].startsWith("HTTP/")) {
      throw new IOException("malformed Mithril response status line: " + statusLine);
    }
    try {
      int status = Integer.parseInt(parts[1]);
      if (status < 100 || status > 599) {
        throw new IOException("Mithril response status out of range: " + statusLine);
      }
      return status;
    } catch (NumberFormatException malformed) {
      throw new IOException("malformed Mithril response status line: " + statusLine);
    }
  }

  /** A parsed header block with its wire size, so callers can budget across blocks (STO3-1). */
  record CountedHeaders(Map<String, List<String>> headers, int bytes, int lines) {}

  static CountedHeaders readHeadersCounted(InputStream in) throws IOException {
    Map<String, List<String>> headers = new LinkedHashMap<>();
    int totalBytes = 0;
    int lines = 0;
    while (true) {
      String line = readLine(in, MAX_HEAD_BYTES);
      if (line == null) {
        throw new EOFException("Mithril response headers ended mid-block");
      }
      totalBytes += line.length() + 2;
      if (totalBytes > MAX_HEAD_BYTES) {
        throw new IOException("Mithril response headers exceed the head budget — refusing");
      }
      if (line.isEmpty()) {
        // ZD199: the terminating blank line is not a header line; "at most 100" means 100 headers.
        return new CountedHeaders(headers, totalBytes, lines);
      }
      if (++lines > MAX_HEAD_LINES) {
        throw new IOException("Mithril response headers exceed the head budget — refusing");
      }
      int colon = line.indexOf(':');
      if (colon <= 0) {
        throw new IOException("malformed Mithril response header line: " + line);
      }
      String name = line.substring(0, colon).trim();
      String value = line.substring(colon + 1).trim();
      headers.computeIfAbsent(name, k -> new ArrayList<>()).add(value);
    }
  }

  /**
   * Read one CRLF-terminated line (ASCII); {@code null} on EOF before any byte. No single line may
   * exceed {@code maxBytes} — a hostile peer cannot grow one header line past the head budget.
   */
  static String readLine(InputStream in, int maxBytes) throws IOException {
    ByteArrayOutputStream line = new ByteArrayOutputStream();
    int b;
    boolean seenCr = false;
    while ((b = in.read()) != -1) {
      if (line.size() > maxBytes) {
        throw new IOException("Mithril response line exceeds " + maxBytes + " bytes — refusing");
      }
      if (b == '\n') {
        // A terminating CR is never buffered (it is deferred in seenCr), so the buffer holds
        // exactly the line content; an interior CR followed by other bytes was flushed above.
        return new String(line.toByteArray(), StandardCharsets.US_ASCII);
      }
      if (seenCr) {
        line.write('\r');
        seenCr = false;
      }
      if (b == '\r') {
        seenCr = true;
      } else {
        line.write(b);
      }
    }
    if (line.size() == 0 && !seenCr) {
      return null;
    }
    return new String(line.toByteArray(), StandardCharsets.US_ASCII);
  }

  static String firstHeader(Map<String, List<String>> headers, String name) {
    for (Map.Entry<String, List<String>> e : headers.entrySet()) {
      if (e.getKey().equalsIgnoreCase(name)) {
        List<String> values = e.getValue();
        return values == null || values.isEmpty() ? null : values.get(0);
      }
    }
    return null;
  }

  /**
   * Wrap the response stream in its framing: {@code chunked} wins over {@code Content-Length} (RFC
   * 9112 §6.3); otherwise exact-length; otherwise read-to-close. The caller owns closing (which
   * closes the socket underneath).
   */
  static InputStream frameBody(RawResponse raw, InputStream in) throws IOException {
    String transferEncoding = firstHeader(raw.headers, "transfer-encoding");
    String contentLength = firstHeader(raw.headers, "content-length");
    if (transferEncoding != null) {
      if (!transferEncoding.equalsIgnoreCase("chunked")
          && !transferEncoding.equalsIgnoreCase("identity")) {
        throw new IOException(
            "unsupported Mithril transfer-encoding '" + transferEncoding + "' — refusing");
      }
      return transferEncoding.equalsIgnoreCase("chunked") ? new ChunkedInput(in) : in;
    }
    if (contentLength != null) {
      final long length;
      try {
        length = Long.parseLong(contentLength.trim());
      } catch (NumberFormatException malformed) {
        throw new IOException("malformed Mithril content-length '" + contentLength + "'");
      }
      if (length < 0) {
        throw new IOException("negative Mithril content-length '" + contentLength + "'");
      }
      return new ExactLengthInput(in, length);
    }
    return in; // close-delimited: read to EOF
  }

  /** Exactly {@code remaining} bytes, then EOF; early EOF is an error, not a truncation. */
  static final class ExactLengthInput extends InputStream {
    private final InputStream in;
    private long remaining;

    ExactLengthInput(InputStream in, long remaining) {
      this.in = in;
      this.remaining = remaining;
    }

    @Override
    public int read() throws IOException {
      if (remaining <= 0) {
        return -1;
      }
      int b = in.read();
      if (b == -1) {
        throw new EOFException("Mithril response ended " + remaining + " byte(s) early");
      }
      remaining--;
      return b;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      if (remaining <= 0) {
        return -1;
      }
      int n = in.read(b, off, (int) Math.min(len, remaining));
      if (n == -1) {
        throw new EOFException("Mithril response ended " + remaining + " byte(s) early");
      }
      remaining -= n;
      return n;
    }
  }

  /** De-chunking reader: strict framing, trailers skipped, malformed chunks fail closed. */
  static final class ChunkedInput extends InputStream {
    private final InputStream in;
    private long remaining = 0;
    private boolean finished = false;

    ChunkedInput(InputStream in) {
      this.in = in;
    }

    @Override
    public int read() throws IOException {
      byte[] one = new byte[1];
      int n = read(one, 0, 1);
      return n == -1 ? -1 : one[0] & 0xFF;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      if (finished) {
        return -1;
      }
      if (remaining <= 0) {
        nextChunk();
        if (finished) {
          return -1;
        }
      }
      int n = in.read(b, off, (int) Math.min(len, remaining));
      if (n == -1) {
        throw new EOFException("Mithril chunked response ended mid-chunk");
      }
      remaining -= n;
      if (remaining == 0) {
        expectCrlf();
      }
      return n;
    }

    private void nextChunk() throws IOException {
      String sizeLine = readLine(in, 1024);
      if (sizeLine == null) {
        throw new EOFException("Mithril chunked response ended mid-framing");
      }
      int semicolon = sizeLine.indexOf(';');
      String sizeHex = (semicolon == -1 ? sizeLine : sizeLine.substring(0, semicolon)).trim();
      final long size;
      try {
        size = Long.parseLong(sizeHex, 16);
      } catch (NumberFormatException malformed) {
        throw new IOException("malformed Mithril chunk size '" + sizeLine + "'");
      }
      if (size < 0) {
        throw new IOException("negative Mithril chunk size '" + sizeLine + "'");
      }
      if (size == 0) {
        // Trailers (if any) run to the first blank line; then the body is done. STO3-1: the
        // trailer block shares the head byte/line budget — previously only each line's length
        // was capped, so endless trailer lines parsed without bound.
        int trailerBytes = 0;
        int trailerLines = 0;
        while (true) {
          String trailer = readLine(in, MAX_HEAD_BYTES);
          if (trailer == null) {
            throw new EOFException("Mithril chunked response ended in trailers");
          }
          trailerBytes += trailer.length() + 2;
          if (trailerBytes > MAX_HEAD_BYTES) {
            throw new IOException("Mithril chunked trailers exceed the head budget — refusing");
          }
          if (trailer.isEmpty()) {
            break;
          }
          if (++trailerLines > MAX_HEAD_LINES) {
            throw new IOException("Mithril chunked trailers exceed the head budget — refusing");
          }
        }
        finished = true;
        return;
      }
      remaining = size;
    }

    private void expectCrlf() throws IOException {
      int cr = in.read();
      int lf = in.read();
      if (cr != '\r' || lf != '\n') {
        throw new IOException("Mithril chunk not CRLF-terminated");
      }
    }
  }

  // --- TLS identity
  // -------------------------------------------------------------------------------

  /**
   * Whether the peer's leaf certificate authenticates {@code host} (RFC 2818 §3.1): SAN dNSNames
   * first (an IP-literal host is matched against SAN iPAddresses instead), falling back to the
   * subject CN only when the certificate carries no SANs at all. A DNS wildcard matches exactly one
   * left-most label ({@code *.example.com} covers {@code a.example.com}, not {@code
   * a.b.example.com} or {@code example.com}). Fail-closed: any parse problem or mismatch is {@code
   * false}.
   */
  static boolean verifyPeer(String host, javax.net.ssl.SSLSession session) {
    try {
      if (session.getCipherSuite() != null && session.getCipherSuite().contains("_anon_")) {
        return false;
      }
      java.security.cert.Certificate[] chain = session.getPeerCertificates();
      if (chain == null
          || chain.length == 0
          || !(chain[0] instanceof java.security.cert.X509Certificate peer)) {
        return false;
      }
      if (isIpLiteral(host)) {
        return matchesIp(host, peer);
      }
      java.util.Collection<java.util.List<?>> sans = peer.getSubjectAlternativeNames();
      if (sans != null) {
        for (java.util.List<?> san : sans) {
          if (san.size() == 2
              && Integer.valueOf(2).equals(san.get(0))
              && san.get(1) instanceof String dns
              && matchesDns(host, dns)) {
            return true;
          }
        }
        return false; // SANs present but none match: the CN is not consulted (RFC 6125 §6.4.4)
      }
      String cn = commonName(peer);
      return cn != null && matchesDns(host, cn);
    } catch (RuntimeException
        | javax.net.ssl.SSLPeerUnverifiedException
        | java.security.cert.CertificateParsingException e) {
      return false;
    }
  }

  /** The subject CN (the pre-SAN fallback), or {@code null} when absent/unparseable. */
  static String commonName(java.security.cert.X509Certificate peer) {
    try {
      for (javax.naming.ldap.Rdn rdn :
          new javax.naming.ldap.LdapName(peer.getSubjectX500Principal().getName()).getRdns()) {
        if ("CN".equalsIgnoreCase(rdn.getType()) && rdn.getValue() instanceof String cn) {
          return cn;
        }
      }
    } catch (javax.naming.InvalidNameException invalid) {
      return null;
    }
    return null;
  }

  /** Case-insensitive DNS match with a single left-most-label wildcard. */
  static boolean matchesDns(String host, String pattern) {
    if (pattern.startsWith("*.")) {
      String suffix = pattern.substring(1); // ".example.com"
      if (host.length() <= suffix.length()
          || !host.regionMatches(
              true, host.length() - suffix.length(), suffix, 0, suffix.length())) {
        return false;
      }
      // The wildcard covers exactly one label: no further dot in the matched part.
      return host.substring(0, host.length() - suffix.length()).indexOf('.') == -1;
    }
    return host.equalsIgnoreCase(pattern);
  }

  /** Whether an IP-literal host equals a SAN iPAddress entry (compared as addresses). */
  static boolean matchesIp(String host, java.security.cert.X509Certificate peer) {
    try {
      InetAddress wanted = InetAddress.getByName(stripBrackets(host));
      java.util.Collection<java.util.List<?>> sans = peer.getSubjectAlternativeNames();
      if (sans == null) {
        return false;
      }
      for (java.util.List<?> san : sans) {
        if (san.size() == 2
            && Integer.valueOf(7).equals(san.get(0))
            && san.get(1) instanceof String ip
            && InetAddress.getByName(ip).equals(wanted)) {
          return true;
        }
      }
      return false;
    } catch (RuntimeException
        | java.net.UnknownHostException
        | java.security.cert.CertificateParsingException e) {
      return false;
    }
  }

  static String stripBrackets(String host) {
    if (host.startsWith("[") && host.endsWith("]")) {
      return host.substring(1, host.length() - 1);
    }
    return host;
  }

  /** Whether {@code host} is an IP literal (v4 dotted-quad or anything colon-bearing). */
  static boolean isIpLiteral(String host) {
    String bare = stripBrackets(host);
    if (bare.contains(":")) {
      return true;
    }
    String[] parts = bare.split("\\.", -1);
    if (parts.length != 4) {
      return false;
    }
    for (String part : parts) {
      try {
        int octet = Integer.parseInt(part);
        if (octet < 0 || octet > 255) {
          return false;
        }
      } catch (NumberFormatException notNumeric) {
        return false;
      }
    }
    return true;
  }

  /**
   * TLS sockets that request the original hostname in SNI. An IP-literal host carries no SNI (SNI
   * names DNS names only); the dial is already pinned, so omitting it there is safe.
   */
  static SSLSocketFactory sniSockets(SSLSocketFactory base, String sniHost) {
    List<SNIServerName> serverNames;
    try {
      serverNames = sniHost == null ? List.of() : List.of(new SNIHostName(sniHost));
    } catch (IllegalArgumentException notDns) {
      serverNames = List.of();
    }
    List<SNIServerName> names = serverNames;
    return new SSLSocketFactory() {
      private java.net.Socket withSni(java.net.Socket socket) {
        if (socket instanceof SSLSocket ssl && !names.isEmpty()) {
          SSLParameters parameters = ssl.getSSLParameters();
          parameters.setServerNames(names);
          ssl.setSSLParameters(parameters);
        }
        return socket;
      }

      @Override
      public java.net.Socket createSocket(
          java.net.Socket socket, String host, int port, boolean autoClose) throws IOException {
        return withSni(base.createSocket(socket, host, port, autoClose));
      }

      @Override
      public java.net.Socket createSocket(String host, int port) throws IOException {
        return withSni(base.createSocket(host, port));
      }

      @Override
      public java.net.Socket createSocket(
          String host, int port, InetAddress localHost, int localPort) throws IOException {
        return withSni(base.createSocket(host, port, localHost, localPort));
      }

      @Override
      public java.net.Socket createSocket(InetAddress host, int port) throws IOException {
        return withSni(base.createSocket(host, port));
      }

      @Override
      public java.net.Socket createSocket(
          InetAddress address, int port, InetAddress localAddress, int localPort)
          throws IOException {
        return withSni(base.createSocket(address, port, localAddress, localPort));
      }

      @Override
      public java.net.Socket createSocket() throws IOException {
        return withSni(base.createSocket());
      }

      @Override
      public String[] getDefaultCipherSuites() {
        return base.getDefaultCipherSuites();
      }

      @Override
      public String[] getSupportedCipherSuites() {
        return base.getSupportedCipherSuites();
      }
    };
  }
}
