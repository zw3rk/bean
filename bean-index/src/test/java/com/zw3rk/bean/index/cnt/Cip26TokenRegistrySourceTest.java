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
package com.zw3rk.bean.index.cnt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.cnt.Cip26TokenRegistrySource.Backend;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link Cip26TokenRegistrySource}: the mirror-dir backend, signature-verified surfacing, the
 * downgrade (stale sequenceNumber) guard, and fail-soft parsing. Synthetic ground truth — every
 * mapping is locally signed via {@link Cip26SignedMappings}; no oracle, no network.
 */
final class Cip26TokenRegistrySourceTest {

  private static final byte[] SK = Cip26SignedMappings.seed(0x7A);

  private static AssetId asset(int policyFill, String assetName) {
    byte[] policy = new byte[28];
    Arrays.fill(policy, (byte) policyFill);
    return new AssetId(policy, assetName.getBytes(StandardCharsets.UTF_8));
  }

  private static void writeMapping(Path mirror, String subject, String json) throws IOException {
    Path dir = Files.createDirectories(mirror.resolve("mappings"));
    Files.writeString(dir.resolve(subject + ".json"), json);
  }

  // ---- mirror-dir backend ----------------------------------------------------------------------

  @Test
  void surfacesVerifiedTickerDecimalsAndLogo(@TempDir Path mirror) throws IOException {
    AssetId bean = asset(0xAB, "BEAN");
    String subject = Cip26Registry.subjectOf(bean);
    String json =
        Cip26SignedMappings.mapping(
            subject,
            SK,
            Cip26SignedMappings.text("name", "Bean Token", 0),
            Cip26SignedMappings.text("ticker", "BEAN", 0),
            Cip26SignedMappings.decimals(6, 0),
            Cip26SignedMappings.logo(new byte[] {(byte) 0x89, 'P', 'N', 'G'}, 0));
    writeMapping(mirror, subject, json);

    Optional<OffChainTokenMetadata> md = Cip26TokenRegistrySource.forMirrorDir(mirror).lookup(bean);
    assertTrue(md.isPresent(), "a verified registry entry resolves");
    assertEquals("Bean Token", md.get().name());
    assertEquals("BEAN", md.get().ticker());
    assertEquals(6, md.get().decimalsOpt().orElseThrow());
    assertTrue(md.get().logo() != null && !md.get().logo().isBlank(), "logo surfaces (base64)");
  }

  @Test
  void unknownSubjectYieldsEmpty(@TempDir Path mirror) throws IOException {
    Files.createDirectories(mirror.resolve("mappings")); // present but empty
    assertTrue(
        Cip26TokenRegistrySource.forMirrorDir(mirror).lookup(asset(0x01, "NONE")).isEmpty(),
        "no mapping file → empty, no crash");
  }

  @Test
  void malformedJsonYieldsEmpty(@TempDir Path mirror) throws IOException {
    AssetId a = asset(0x02, "BAD");
    String subject = Cip26Registry.subjectOf(a);
    writeMapping(mirror, subject, "{ this is : not json ]");
    assertTrue(
        Cip26TokenRegistrySource.forMirrorDir(mirror).lookup(a).isEmpty(),
        "malformed JSON → empty, never throws into the lookup");
  }

  @Test
  void tamperedSignatureDropsTheProperty(@TempDir Path mirror) throws IOException {
    AssetId a = asset(0x03, "TAMP");
    String subject = Cip26Registry.subjectOf(a);
    String json =
        Cip26SignedMappings.mapping(subject, SK, Cip26SignedMappings.text("ticker", "GOOD", 0));
    // Corrupt one hex nibble of the signature — the property must no longer verify.
    String tampered = json.replace("\"signature\":\"", "\"signature\":\"00");
    writeMapping(mirror, subject, tampered);
    assertTrue(
        Cip26TokenRegistrySource.forMirrorDir(mirror).lookup(a).isEmpty(),
        "a bad signature drops the only property → nothing verified → empty");
  }

  @Test
  void unsignedPropertyIsNotSurfaced(@TempDir Path mirror) throws IOException {
    AssetId a = asset(0x04, "UNS");
    String subject = Cip26Registry.subjectOf(a);
    // A well-formed entry whose ticker carries NO signatures — must be dropped (trust requires
    // one).
    String json =
        "{\"subject\":\""
            + subject
            + "\",\"ticker\":{\"value\":\"NOPE\",\"sequenceNumber\":0,\"signatures\":[]}}";
    writeMapping(mirror, subject, json);
    assertTrue(Cip26TokenRegistrySource.forMirrorDir(mirror).lookup(a).isEmpty());
  }

  @Test
  void subjectMismatchRejectsTheEntry(@TempDir Path mirror) throws IOException {
    AssetId a = asset(0x05, "MISMATCH");
    String subject = Cip26Registry.subjectOf(a);
    // The signed mapping declares a DIFFERENT subject than the queried one → self-auth fails.
    String otherSubject = Cip26Registry.subjectOf(asset(0x06, "OTHER"));
    String json =
        Cip26SignedMappings.mapping(
            otherSubject, SK, Cip26SignedMappings.text("ticker", "BEAN", 0));
    writeMapping(mirror, subject, json); // stored under the queried subject's file name
    assertTrue(
        Cip26TokenRegistrySource.forMirrorDir(mirror).lookup(a).isEmpty(),
        "subject in the file != queried subject → whole entry rejected");
  }

  // ---- downgrade (stale sequenceNumber) guard --------------------------------------------------

  @Test
  void rejectsAStaleSequenceNumberOnRefresh() {
    AssetId a = asset(0x07, "SEQ");
    String subject = Cip26Registry.subjectOf(a);
    // A stub backend whose served mapping we can swap; a clock-driven cache so we control expiry.
    String[] served = {
      Cip26SignedMappings.mapping(subject, SK, Cip26SignedMappings.text("ticker", "V5", 5))
    };
    Backend backend = s -> Optional.of(served[0]);
    long[] now = {0};
    Cip26MetadataCache cache = new Cip26MetadataCache(100, Duration.ofNanos(100), () -> now[0]);
    Cip26TokenRegistrySource source = new Cip26TokenRegistrySource(backend, cache);

    assertEquals("V5", source.lookup(a).orElseThrow().ticker(), "seq 5 accepted (high-water=5)");

    // The mirror is replaced with a validly-signed but OLDER seq (a downgrade attempt).
    served[0] =
        Cip26SignedMappings.mapping(subject, SK, Cip26SignedMappings.text("ticker", "V3", 3));
    now[0] = 200; // force the cached entry to expire → re-resolve
    assertTrue(
        source.lookup(a).isEmpty(),
        "a lower sequenceNumber than one already accepted is rejected as stale");
  }

  @Test
  void acceptsAnEqualOrHigherSequenceNumberOnRefresh() {
    AssetId a = asset(0x08, "SEQ2");
    String subject = Cip26Registry.subjectOf(a);
    String[] served = {
      Cip26SignedMappings.mapping(subject, SK, Cip26SignedMappings.text("ticker", "V5", 5))
    };
    Backend backend = s -> Optional.of(served[0]);
    long[] now = {0};
    Cip26MetadataCache cache = new Cip26MetadataCache(100, Duration.ofNanos(100), () -> now[0]);
    Cip26TokenRegistrySource source = new Cip26TokenRegistrySource(backend, cache);

    assertEquals("V5", source.lookup(a).orElseThrow().ticker());
    served[0] =
        Cip26SignedMappings.mapping(subject, SK, Cip26SignedMappings.text("ticker", "V7", 7));
    now[0] = 200;
    assertEquals("V7", source.lookup(a).orElseThrow().ticker(), "a higher seq is accepted");
  }

  // ---- caching behaviour -----------------------------------------------------------------------

  @Test
  void cachesSoTheBackendIsHitOncePerTtl() {
    AssetId a = asset(0x09, "CACHE");
    String subject = Cip26Registry.subjectOf(a);
    String json =
        Cip26SignedMappings.mapping(subject, SK, Cip26SignedMappings.text("ticker", "C", 0));
    int[] calls = {0};
    Backend counting =
        s -> {
          calls[0]++;
          return Optional.of(json);
        };
    long[] now = {0};
    Cip26MetadataCache cache = new Cip26MetadataCache(100, Duration.ofNanos(1_000), () -> now[0]);
    Cip26TokenRegistrySource source = new Cip26TokenRegistrySource(counting, cache);

    source.lookup(a);
    source.lookup(a);
    source.lookup(a);
    assertEquals(1, calls[0], "the backend is consulted once; subsequent lookups hit the cache");
  }

  @Test
  void transientBackendErrorIsNotNegativelyCached() {
    AssetId a = asset(0x0A, "ERR");
    boolean[] fail = {true};
    Backend flaky =
        s -> {
          if (fail[0]) {
            throw new IOException("transient");
          }
          return Optional.of(
              Cip26SignedMappings.mapping(
                  Cip26Registry.subjectOf(a), SK, Cip26SignedMappings.text("ticker", "OK", 0)));
        };
    long[] now = {0};
    Cip26MetadataCache cache =
        new Cip26MetadataCache(100, Duration.ofNanos(1_000_000), () -> now[0]);
    Cip26TokenRegistrySource source = new Cip26TokenRegistrySource(flaky, cache);

    assertTrue(source.lookup(a).isEmpty(), "a transient error yields empty");
    fail[0] = false; // the backend recovers
    assertEquals(
        "OK",
        source.lookup(a).orElseThrow().ticker(),
        "the transient error was NOT negatively cached — the recovered lookup succeeds");
  }

  // ---- fromConfig dispatch ---------------------------------------------------------------------

  @Test
  void fromConfigDispatchesUrlVsMirrorDir(@TempDir Path mirror) throws IOException {
    Files.createDirectories(mirror.resolve("mappings"));
    // A directory spec builds a mirror-dir source (a lookup just returns empty for an unknown
    // asset).
    assertFalse(
        Cip26TokenRegistrySource.fromConfig(mirror.toString()) == null, "mirror-dir config builds");
    // A URL spec builds an HTTP source without connecting (construction only).
    assertFalse(
        Cip26TokenRegistrySource.fromConfig("https://tokens.cardano.org") == null,
        "url config builds an http source");
  }
}
