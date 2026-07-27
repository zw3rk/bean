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

import com.zw3rk.bean.index.cnt.Cip26Attestation.Attestor;
import com.zw3rk.bean.index.http.JsonParser;
import com.zw3rk.bean.kalxas.model.AssetId;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * A network-backed {@link OffChainTokenMetadataSource}: resolves off-chain
 * ticker/decimals/logo/url/ name/description for a native asset from the Cardano Token Registry
 * (CIP-26), verifying every property's attestation signatures before surfacing it. This is the
 * production implementation of the seam that {@code ScanAssetApi} layers over the on-chain
 * CIP-25/68 metadata (on-chain wins; the registry fills the gaps).
 *
 * <h2>Two backends behind a {@link Backend} seam</h2>
 *
 * <ul>
 *   <li><b>Mirror-dir (recommended, {@link #forMirrorDir}).</b> Reads {@code
 *       <mirror>/mappings/<subject>.json} from a locally-synced clone of {@code
 *       cardano-foundation/cardano-token-registry}. Filesystem only — <em>no per-request
 *       egress</em>. Keeping the mirror current (a periodic {@code git pull}/rsync on the host) is
 *       an <b>out-of-band ops step</b>, not this code's job — the source just reads the directory.
 *   <li><b>HTTP metadata-server (fallback, {@link #forMetadataServer}).</b> A {@code
 *       tokens.cardano.org}-style {@code /metadata/<subject>} endpoint. The fetch reuses {@link
 *       Cip26HttpBackend}, which mirrors {@code AnchorResolver}'s hardening verbatim: a no-redirect
 *       {@link java.net.http.HttpClient}, the {@link
 *       com.zw3rk.bean.index.anchor.AddressPolicy} SSRF guard, a {@code maxBytes} cap, and a
 *       request timeout.
 * </ul>
 *
 * <h2>Trust — every surfaced property is signature-verified</h2>
 *
 * The mapping's top-level {@code subject} must equal the queried asset's subject
 * (self-authenticating — the subject <em>is</em> the on-chain policy‖assetName). For each display
 * property, {@link Cip26Attestation} recomputes the CIP-26 digest and verifies its Ed25519
 * signatures; a property is surfaced only if it verifies and its {@code sequenceNumber} is not
 * stale (a downgrade below the highest value previously accepted for that subject+property is
 * rejected). Unverified properties are dropped, never surfaced.
 *
 * <h2>Bounded cache</h2>
 *
 * Resolutions (positive and negative) are cached in a bounded LRU + TTL {@link Cip26MetadataCache}
 * so a large registry never blows heap and a missing subject isn't re-fetched every lookup. {@link
 * #lookup} is cache-first: a fresh hit is a pure read; a miss resolves through the backend once and
 * caches the result. {@link #refreshCached} re-resolves the currently-cached subjects (drive it on
 * a schedule to pick up mirror updates before their TTL lapses).
 */
public final class Cip26TokenRegistrySource implements OffChainTokenMetadataSource {

  /** The raw mapping fetch — a mirror-dir read or an HTTP GET. */
  @FunctionalInterface
  public interface Backend {
    /** The raw mapping JSON for {@code subject}, or empty when the registry has no entry. */
    Optional<String> fetchMapping(String subject) throws IOException, InterruptedException;
  }

  private static final HexFormat HEX = HexFormat.of();

  private final Backend backend;
  private final Cip26MetadataCache cache;
  // Highest verified sequenceNumber accepted per "subject\0property" — the downgrade guard.
  // Bounded LRU (tiny longs), guarded by its own monitor, so it can't grow the heap unboundedly.
  private final LinkedHashMap<String, Long> seqHighWater;

  // A generous, fixed cap on the downgrade-guard's high-water map (tiny longs, ~6 per subject) so
  // it
  // cannot grow the heap unboundedly across distinct subjects; oldest keys age out LRU.
  private static final int SEQ_HIGH_WATER_MAX = 400_000;

  public Cip26TokenRegistrySource(Backend backend, Cip26MetadataCache cache) {
    this.backend = Objects.requireNonNull(backend, "backend");
    this.cache = Objects.requireNonNull(cache, "cache");
    this.seqHighWater =
        new LinkedHashMap<>(1024, 0.75f, true) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            return size() > SEQ_HIGH_WATER_MAX;
          }
        };
  }

  // ---- factories -------------------------------------------------------------------------------

  /** A mirror-dir–backed source with a default bounded cache. */
  public static Cip26TokenRegistrySource forMirrorDir(Path mirrorRoot) {
    return new Cip26TokenRegistrySource(
        new Cip26MirrorDirBackend(mirrorRoot), new Cip26MetadataCache());
  }

  /**
   * An HTTP metadata-server–backed source (default SSRF/timeout/size hardening) + default cache.
   */
  public static Cip26TokenRegistrySource forMetadataServer(String baseUrl) {
    return new Cip26TokenRegistrySource(Cip26HttpBackend.of(baseUrl), new Cip26MetadataCache());
  }

  /**
   * Build from a {@code --token-registry} spec: an {@code http(s)://…} metadata-server URL, else a
   * local mirror-directory path.
   */
  public static Cip26TokenRegistrySource fromConfig(String spec) {
    Objects.requireNonNull(spec, "spec");
    String s = spec.strip();
    if (s.regionMatches(true, 0, "http://", 0, 7) || s.regionMatches(true, 0, "https://", 0, 8)) {
      return forMetadataServer(s);
    }
    return forMirrorDir(Path.of(s));
  }

  // ---- the seam --------------------------------------------------------------------------------

  @Override
  public Optional<OffChainTokenMetadata> lookup(AssetId asset) {
    String subject = Cip26Registry.subjectOf(asset);
    Optional<Optional<OffChainTokenMetadata>> hit = cache.get(subject);
    if (hit.isPresent()) {
      return hit.get(); // fresh cache hit (positive or negative) — non-blocking
    }
    return resolve(subject);
  }

  /** Re-resolve every currently-cached subject (drive on a schedule to pick up mirror updates). */
  public void refreshCached() {
    for (String subject : cache.cachedSubjects()) {
      resolve(subject);
    }
  }

  // ---- resolution ------------------------------------------------------------------------------

  private Optional<OffChainTokenMetadata> resolve(String subject) {
    Optional<String> mapping;
    try {
      mapping = backend.fetchMapping(subject);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return Optional.empty(); // transient — do not poison the cache
    } catch (IOException e) {
      return Optional.empty(); // transient — do not poison the cache (re-try on the next lookup)
    }
    if (mapping.isEmpty()) {
      cache.put(subject, Optional.empty()); // definitive: no registry entry (negative cache)
      return Optional.empty();
    }
    Optional<OffChainTokenMetadata> resolved = parseAndVerify(subject, mapping.get());
    cache.put(subject, resolved);
    return resolved;
  }

  /** Parse a mapping file and surface only signature-verified, non-stale properties. */
  private Optional<OffChainTokenMetadata> parseAndVerify(String subject, String mappingJson) {
    Object parsed;
    try {
      parsed = JsonParser.parse(mappingJson);
    } catch (RuntimeException e) {
      return Optional.empty(); // malformed JSON — never crash a lookup
    }
    if (!(parsed instanceof Map<?, ?> map)) {
      return Optional.empty();
    }
    // Self-authentication: the mapping's subject must be the queried asset's subject.
    Object declared = map.get("subject");
    if (!(declared instanceof String s) || !s.equalsIgnoreCase(subject)) {
      return Optional.empty();
    }

    String name = verifiedText(subject, "name", map.get("name"));
    String ticker = verifiedText(subject, "ticker", map.get("ticker"));
    String description = verifiedText(subject, "description", map.get("description"));
    String url = verifiedText(subject, "url", map.get("url"));
    Integer decimals = verifiedDecimals(subject, map.get("decimals"));
    String logo = verifiedLogo(subject, map.get("logo"));

    if (name == null
        && ticker == null
        && description == null
        && url == null
        && decimals == null
        && logo == null) {
      return Optional.empty(); // nothing verified → cache as a negative
    }
    return Optional.of(new OffChainTokenMetadata(name, ticker, description, decimals, url, logo));
  }

  // ---- per-property verification ---------------------------------------------------------------

  /** Verify a text-valued property (name/ticker/description/url), returning its value or null. */
  private String verifiedText(String subject, String property, Object propertyObj) {
    if (!(propertyObj instanceof Map<?, ?> prop)) {
      return null;
    }
    if (!(prop.get("value") instanceof String value)) {
      return null;
    }
    long seq = sequenceNumber(prop);
    byte[] digest =
        Cip26Attestation.digest(subject, property, Cip26Attestation.textValue(value), seq);
    return accept(subject, property, seq, prop, digest) ? value : null;
  }

  /** Verify the decimals property, returning its value or null. */
  private Integer verifiedDecimals(String subject, Object propertyObj) {
    if (!(propertyObj instanceof Map<?, ?> prop)) {
      return null;
    }
    if (!(prop.get("value") instanceof Long value) || value < 0 || value > Integer.MAX_VALUE) {
      return null;
    }
    long seq = sequenceNumber(prop);
    byte[] digest =
        Cip26Attestation.digest(subject, "decimals", Cip26Attestation.intValue(value), seq);
    return accept(subject, "decimals", seq, prop, digest) ? value.intValue() : null;
  }

  /**
   * Verify the logo property (base64 value hashed over its raw bytes), returning the base64 or
   * null.
   */
  private String verifiedLogo(String subject, Object propertyObj) {
    if (!(propertyObj instanceof Map<?, ?> prop)) {
      return null;
    }
    if (!(prop.get("value") instanceof String base64)) {
      return null;
    }
    byte[] raw;
    try {
      raw = Base64.getDecoder().decode(base64);
    } catch (IllegalArgumentException e) {
      return null; // not valid base64 → cannot form the CIP-26 digest
    }
    long seq = sequenceNumber(prop);
    byte[] digest = Cip26Attestation.digest(subject, "logo", Cip26Attestation.bytesValue(raw), seq);
    return accept(subject, "logo", seq, prop, digest) ? base64 : null;
  }

  /** Signature-verify {@code digest} against the property's attestors, then apply the seq guard. */
  private boolean accept(String subject, String property, long seq, Map<?, ?> prop, byte[] digest) {
    List<Attestor> attestors = attestors(prop.get("signatures"));
    if (!Cip26Attestation.verify(digest, attestors)) {
      return false;
    }
    return notStale(subject + '\0' + property, seq);
  }

  /** The downgrade guard: reject a seq below the highest previously accepted; else record it. */
  private boolean notStale(String key, long seq) {
    synchronized (seqHighWater) {
      Long prior = seqHighWater.get(key);
      if (prior != null && seq < prior) {
        return false; // stale — a lower sequenceNumber than one already accepted
      }
      if (prior == null || seq > prior) {
        seqHighWater.put(key, seq);
      }
      return true;
    }
  }

  private static long sequenceNumber(Map<?, ?> prop) {
    return prop.get("sequenceNumber") instanceof Long n && n >= 0 ? n : 0L;
  }

  /** Parse the {@code signatures} array into {@link Attestor}s (skips malformed / wrong-length). */
  private static List<Attestor> attestors(Object signatures) {
    if (!(signatures instanceof List<?> list)) {
      return List.of();
    }
    java.util.ArrayList<Attestor> out = new java.util.ArrayList<>(list.size());
    for (Object o : list) {
      if (!(o instanceof Map<?, ?> sig)) {
        continue;
      }
      byte[] pub = hex(sig.get("publicKey"));
      byte[] s = hex(sig.get("signature"));
      if (pub != null && s != null) {
        out.add(new Attestor(pub, s));
      }
    }
    return out;
  }

  private static byte[] hex(Object o) {
    if (!(o instanceof String s)) {
      return null;
    }
    try {
      return HEX.parseHex(s.toLowerCase(Locale.ROOT));
    } catch (IllegalArgumentException e) {
      return null;
    }
  }
}
