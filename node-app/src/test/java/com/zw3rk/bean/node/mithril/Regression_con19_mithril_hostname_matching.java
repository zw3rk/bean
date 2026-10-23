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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.List;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>CON-19, hostname matching</b>: the pinned dial uses an IP-literal URL, so the transport
 * verifies the peer certificate against the original hostname itself (the JDK only checks the URL
 * host). The rules are RFC 2818 §3.1: SAN dNSNames first, single-label wildcards, CN fallback only
 * when no SAN exists, IP literals against SAN iPAddresses. Certificates come from the test JDK's
 * {@code keytool}; sessions are stubs carrying those certificates.
 */
final class Regression_con19_mithril_hostname_matching {

  private static void keytool(Path keytool, Path dir, String alias, String dname, String sans)
      throws Exception {
    run(
        keytool,
        " -genkeypair -keyalg RSA -keysize 2048 -alias "
            + alias
            + " -dname "
            + dname
            + " -ext san="
            + sans
            + " -validity 2 -keystore "
            + dir.resolve(alias + ".p12")
            + " -storepass changeit -storetype PKCS12 -noprompt");
    run(
        keytool,
        " -exportcert -alias "
            + alias
            + " -keystore "
            + dir.resolve(alias + ".p12")
            + " -storepass changeit -file "
            + dir.resolve(alias + ".cer")
            + " -noprompt");
  }

  private static X509Certificate loadCert(Path file) throws Exception {
    try (InputStream in = new FileInputStream(file.toFile())) {
      return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
    }
  }

  private static void run(Path keytool, String args) throws Exception {
    List<String> command = new java.util.ArrayList<>(List.of(keytool.toString()));
    command.addAll(List.of(args.trim().split(" +")));
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    String output =
        new String(
            process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
    int exit = process.waitFor();
    assertEquals(0, exit, "keytool failed: " + output);
  }

  /**
   * An {@link SSLSession} stub carrying one peer certificate (cipher + SNI are irrelevant here).
   */
  private static SSLSession sessionWith(X509Certificate peer) {
    java.security.cert.Certificate[] chain = {peer};
    return new SSLSession() {
      @Override
      public java.security.cert.Certificate[] getPeerCertificates() {
        return chain.clone();
      }

      @Override
      public java.security.cert.Certificate[] getLocalCertificates() {
        return null;
      }

      @Override
      public String getCipherSuite() {
        return "TLS_AES_128_GCM_SHA256";
      }

      @Override
      public int getApplicationBufferSize() {
        return 0;
      }

      @Override
      public String getProtocol() {
        return "TLSv1.3";
      }

      @Override
      public String getPeerHost() {
        return "127.0.0.1";
      }

      @Override
      public int getPeerPort() {
        return 443;
      }

      @Override
      public long getCreationTime() {
        return 0;
      }

      @Override
      public long getLastAccessedTime() {
        return 0;
      }

      @Override
      public void invalidate() {}

      @Override
      public boolean isValid() {
        return true;
      }

      @Override
      public void putValue(String name, Object value) {}

      @Override
      public Object getValue(String name) {
        return null;
      }

      @Override
      public void removeValue(String name) {}

      @Override
      public String[] getValueNames() {
        return new String[0];
      }

      @Override
      public javax.security.cert.X509Certificate[] getPeerCertificateChain() {
        return new javax.security.cert.X509Certificate[0];
      }

      @Override
      public java.security.Principal getPeerPrincipal() {
        return peer.getSubjectX500Principal();
      }

      @Override
      public java.security.Principal getLocalPrincipal() {
        return null;
      }

      @Override
      public int getPacketBufferSize() {
        return 0;
      }

      @Override
      public javax.net.ssl.SSLSessionContext getSessionContext() {
        return null;
      }

      @Override
      public byte[] getId() {
        return new byte[0];
      }
    };
  }

  // --- pure matching rules (no certificates) -----------------------------------------------------

  @Test
  void dnsExactAndCaseInsensitive() {
    assertTrue(PinnedHttpsTransport.matchesDns("cdn.example", "cdn.example"));
    assertTrue(PinnedHttpsTransport.matchesDns("CDN.EXAMPLE", "cdn.example"));
    assertFalse(PinnedHttpsTransport.matchesDns("cdn.example", "other.example"));
    assertFalse(PinnedHttpsTransport.matchesDns("cdn.example", "cdn.example.org"));
  }

  @Test
  void wildcardCoversExactlyOneLeftLabel() {
    assertTrue(PinnedHttpsTransport.matchesDns("a.example.com", "*.example.com"));
    assertFalse(
        PinnedHttpsTransport.matchesDns("a.b.example.com", "*.example.com"),
        "a wildcard must not span labels");
    assertFalse(
        PinnedHttpsTransport.matchesDns("example.com", "*.example.com"),
        "a wildcard must not match the bare domain");
    assertFalse(PinnedHttpsTransport.matchesDns("aexample.com", "*.example.com"));
  }

  @Test
  void ipLiteralDetection() {
    assertTrue(PinnedHttpsTransport.isIpLiteral("127.0.0.1"));
    assertTrue(PinnedHttpsTransport.isIpLiteral("203.0.113.7"));
    assertTrue(PinnedHttpsTransport.isIpLiteral("::1"));
    assertTrue(PinnedHttpsTransport.isIpLiteral("[::1]"));
    assertTrue(PinnedHttpsTransport.isIpLiteral("2001:db8::1"));
    assertFalse(PinnedHttpsTransport.isIpLiteral("cdn.example"));
    assertFalse(PinnedHttpsTransport.isIpLiteral("1.2.3"));
    assertFalse(PinnedHttpsTransport.isIpLiteral("1.2.3.999"));
  }

  // --- certificate-backed rules ------------------------------------------------------------------

  @Test
  void sanExactAndWildcardMatchButCnIsIgnoredWhenSansExist(@TempDir Path dir) throws Exception {
    Path keytool = Path.of(System.getProperty("java.home")).resolve("bin").resolve("keytool");
    Assumptions.assumeTrue(Files.isExecutable(keytool), "the test JDK must ship keytool");
    keytool(keytool, dir, "san", "CN=ignored.example", "dns:cdn.example,dns:*.wild.example");
    X509Certificate cert = loadCert(dir.resolve("san.cer"));

    assertTrue(PinnedHttpsTransport.verifyPeer("cdn.example", sessionWith(cert)));
    assertTrue(PinnedHttpsTransport.verifyPeer("a.wild.example", sessionWith(cert)));
    assertFalse(
        PinnedHttpsTransport.verifyPeer("ignored.example", sessionWith(cert)),
        "with SANs present the CN must not authenticate");
    assertFalse(PinnedHttpsTransport.verifyPeer("evil.example", sessionWith(cert)));
  }

  @Test
  void cnFallbackAppliesOnlyWithoutSans(@TempDir Path dir) throws Exception {
    Path keytool = Path.of(System.getProperty("java.home")).resolve("bin").resolve("keytool");
    Assumptions.assumeTrue(Files.isExecutable(keytool), "the test JDK must ship keytool");
    // keytool always adds a SAN for the CN? No: without -ext, the cert carries no SAN extension.
    run(
        keytool,
        " -genkeypair -keyalg RSA -keysize 2048 -alias cn -dname CN=legacy.example -validity 2"
            + " -keystore "
            + dir.resolve("cn.p12")
            + " -storepass changeit -storetype PKCS12 -noprompt");
    run(
        keytool,
        " -exportcert -alias cn -keystore "
            + dir.resolve("cn.p12")
            + " -storepass changeit -file "
            + dir.resolve("cn.cer")
            + " -noprompt");
    X509Certificate cert = loadCert(dir.resolve("cn.cer"));

    assertTrue(
        PinnedHttpsTransport.verifyPeer("legacy.example", sessionWith(cert)),
        "a SAN-less certificate still authenticates via its CN");
    assertFalse(PinnedHttpsTransport.verifyPeer("other.example", sessionWith(cert)));
  }

  @Test
  void ipLiteralMatchesSanIpAddress(@TempDir Path dir) throws Exception {
    Path keytool = Path.of(System.getProperty("java.home")).resolve("bin").resolve("keytool");
    Assumptions.assumeTrue(Files.isExecutable(keytool), "the test JDK must ship keytool");
    keytool(keytool, dir, "ip", "CN=ip.example", "ip:10.9.9.9");
    X509Certificate cert = loadCert(dir.resolve("ip.cer"));

    assertTrue(PinnedHttpsTransport.verifyPeer("10.9.9.9", sessionWith(cert)));
    assertFalse(PinnedHttpsTransport.verifyPeer("10.9.9.10", sessionWith(cert)));
    assertFalse(
        PinnedHttpsTransport.verifyPeer("ip.example", sessionWith(cert)),
        "a DNS name must not match an IP-only certificate");
  }
}
