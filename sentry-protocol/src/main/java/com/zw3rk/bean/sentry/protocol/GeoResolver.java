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
package com.zw3rk.bean.sentry.protocol;

/**
 * An <b>offline</b>, in-process resolver from a raw peer host/IP to coarse, privacy-safe geo/ASN
 * labels (Workstream B; lode/plan/bean-sentry-enrichment-design.md §B). It runs at handshake,
 * <em>before the raw host is discarded</em>, and emits only an ASN + ASN org + 2-letter country —
 * <b>never</b> a raw IP, hostname, city, or lat/long (privacy design §8).
 *
 * <p>Resolution must be a pure local lookup (no per-connection network call): implementations
 * bundle or mount their dataset. The buildable in-repo implementation is {@link BundledGeoResolver}
 * (a small, clearly-labelled <em>sample</em> CSV); the production-accuracy path is an infra-gated
 * MaxMind {@code .mmdb} resolver behind this same interface — see the §B status note.
 */
public interface GeoResolver {

  /**
   * Resolve coarse geo/ASN labels for {@code hostOrIp}. Never throws on an unresolvable or
   * malformed input — returns {@link GeoData#UNKNOWN} instead (a label is never a gate). Private /
   * reserved ranges resolve to a country of {@code "ZZ"} with no ASN (they carry no public
   * attribution).
   */
  GeoData resolve(String hostOrIp);

  /** A resolver that knows nothing — every lookup is {@link GeoData#UNKNOWN}. */
  GeoResolver NONE = hostOrIp -> GeoData.UNKNOWN;

  /**
   * The coarse, privacy-safe labels for one peer: its autonomous-system number, the ASN's
   * organisation name, and an ISO-3166 2-letter country code. Intentionally <b>nothing finer</b> —
   * no city, no lat/long, no raw address (privacy design §8).
   *
   * @param asn the autonomous-system number, or {@code 0} when unknown
   * @param asnOrg the ASN organisation name, or {@code ""} when unknown
   * @param countryCode the 2-letter country code ({@code ""} unknown; {@code "ZZ"}
   *     private/reserved)
   */
  record GeoData(long asn, String asnOrg, String countryCode) {

    public GeoData {
      // Normalise null at this boundary (callers pass parsed CSV / mmdb fields) to the "" sentinel
      // so downstream never sees a null label.
      asnOrg = asnOrg == null ? "" : asnOrg;
      countryCode = countryCode == null ? "" : countryCode;
    }

    /** No information at all — the default when a host cannot be resolved. */
    public static final GeoData UNKNOWN = new GeoData(0L, "", "");

    /** A private / reserved address: no public ASN, the reserved {@code "ZZ"} country sentinel. */
    public static final GeoData PRIVATE = new GeoData(0L, "", "ZZ");
  }
}
