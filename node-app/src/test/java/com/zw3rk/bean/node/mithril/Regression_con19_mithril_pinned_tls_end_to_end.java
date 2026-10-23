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

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.node.mithril.MithrilFetchPolicy.ValidatedFetch;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>CON-19, end to end</b>: pinning the TCP dial to the validated address must not weaken TLS —
 * the handshake still carries the original hostname in SNI, the Host header still names it, and the
 * peer certificate is still verified against it. Proved against a real local TLS server
 * (self-signed cert from the test JDK's {@code keytool}, trusted by a test-only {@link
 * SSLContext}): the server <i>requires</i> the SNI name via an {@code SNIMatcher}, so a dial that
 * dropped SNI (or verified against the IP literal) fails the handshake instead of returning the
 * body.
 */
final class Regression_con19_mithril_pinned_tls_end_to_end {

  private static final String HOST = "pinned.test";

  @Test
  void pinnedDialKeepsSniHostHeaderAndHostnameVerification(@TempDir Path dir) throws Exception {
    Path keytool = Path.of(System.getProperty("java.home")).resolve("bin").resolve("keytool");
    Assumptions.assumeTrue(
        Files.isExecutable(keytool), "the test JDK must ship keytool: " + keytool);
    Path keystore = dir.resolve("srv.p12");
    Path certFile = dir.resolve("srv.cer");

    run(
        keytool,
        " -genkeypair -keyalg RSA -keysize 2048 -alias srv -dname CN="
            + HOST
            + " -ext SAN=dns:"
            + HOST
            + " -validity 2 -keystore "
            + keystore
            + " -storepass changeit -storetype PKCS12 -noprompt");
    run(
        keytool,
        " -exportcert -alias srv -keystore "
            + keystore
            + " -storepass changeit -file "
            + certFile
            + " -noprompt");

    SSLContext serverContext = SSLContext.getInstance("TLS");
    KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
    KeyStore store = KeyStore.getInstance("PKCS12");
    try (InputStream in = new FileInputStream(keystore.toFile())) {
      store.load(in, "changeit".toCharArray());
    }
    keys.init(store, "changeit".toCharArray());
    serverContext.init(keys.getKeyManagers(), null, null);

    Certificate clientTrust;
    try (InputStream in = new FileInputStream(certFile.toFile())) {
      clientTrust = CertificateFactory.getInstance("X.509").generateCertificate(in);
    }
    KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
    trustStore.load(null, null);
    trustStore.setCertificateEntry("srv", clientTrust);
    TrustManagerFactory trusts =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    trusts.init(trustStore);
    SSLContext clientContext = SSLContext.getInstance("TLS");
    clientContext.init(null, trusts.getTrustManagers(), null);

    AtomicReference<String> seenHostHeader = new AtomicReference<>();
    SSLServerSocket listener =
        (SSLServerSocket)
            serverContext
                .getServerSocketFactory()
                .createServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
    // Refuse any handshake whose SNI is not the original hostname: a pinning implementation that
    // drops SNI dies here instead of returning the body.
    var parameters = listener.getSSLParameters();
    parameters.setSNIMatchers(List.of(SNIHostName.createSNIMatcher(HOST)));
    listener.setSSLParameters(parameters);
    Thread server =
        Thread.ofVirtual()
            .start(
                () -> {
                  try (SSLSocket socket = (SSLSocket) listener.accept()) {
                    ByteArrayOutputStream request = new ByteArrayOutputStream();
                    int b;
                    // Read the HTTP head (ends in \r\n\r\n); the read drives the handshake.
                    while ((b = socket.getInputStream().read()) != -1) {
                      request.write(b);
                      byte[] head = request.toByteArray();
                      int n = head.length;
                      if (n >= 4
                          && head[n - 4] == '\r'
                          && head[n - 3] == '\n'
                          && head[n - 2] == '\r'
                          && head[n - 1] == '\n') {
                        break;
                      }
                    }
                    for (String line : request.toString(StandardCharsets.UTF_8).split("\r\n")) {
                      if (line.regionMatches(true, 0, "Host:", 0, 5)) {
                        seenHostHeader.set(line.substring(5).trim());
                      }
                    }
                    byte[] body = "pinned-ok".getBytes(StandardCharsets.UTF_8);
                    String head =
                        "HTTP/1.1 200 OK\r\nContent-Length: "
                            + body.length
                            + "\r\nConnection: close\r\n\r\n";
                    socket.getOutputStream().write(head.getBytes(StandardCharsets.UTF_8));
                    socket.getOutputStream().write(body);
                    socket.getOutputStream().flush();
                  } catch (Exception expected) {
                    // A failed handshake (wrong SNI) lands here; the client assertion decides.
                  }
                });
    int port = listener.getLocalPort();
    try {
      // "pinned.test" never resolves: the dial below must go to the pinned loopback address,
      // or it fails with UnknownHost instead of returning the body.
      ValidatedFetch target =
          new ValidatedFetch(
              URI.create("https://" + HOST + ":" + port + "/object"),
              HOST,
              port,
              List.of(InetAddress.getByName("127.0.0.1")));
      PinnedHttpsTransport transport = new PinnedHttpsTransport(clientContext.getSocketFactory());
      PinnedTransport.Response response =
          transport.open(
              target,
              InetAddress.getByName("127.0.0.1"),
              Duration.ofSeconds(10),
              Duration.ofSeconds(10));
      assertEquals(200, response.statusCode());
      assertEquals("pinned-ok", new String(response.body().readAllBytes(), StandardCharsets.UTF_8));
      response.body().close();
      assertEquals(
          HOST + ":" + port,
          seenHostHeader.get(),
          "the Host header must name the original hostname, not the IP literal");
    } finally {
      listener.close();
      server.join(10_000);
    }
  }

  private static void run(Path keytool, String args) throws Exception {
    List<String> command = new java.util.ArrayList<>(List.of(keytool.toString()));
    command.addAll(List.of(args.trim().split(" +")));
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    int exit = process.waitFor();
    assertEquals(0, exit, "keytool failed: " + output);
  }
}
