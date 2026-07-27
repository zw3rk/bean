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

import com.zw3rk.bean.kalxas.model.AssetId;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Objects;
import java.util.Optional;

/**
 * Fetch off-chain Cardano Token Registry (CIP-26) entries over HTTPS (ADR-0011, Tier&nbsp;1.5 CNT)
 * — the live half of the registry overlay (the parse + {@link Cip26Registry} model are already
 * built). Resolves the {@code mappings/<subject>.json} file (subject = base16 {@code policyId ‖
 * assetName}) from the {@code cardano-foundation/cardano-token-registry} raw GitHub tree by
 * default, and feeds it through {@link Cip26Registry#parseEntry}. A 404 means "no registry entry"
 * (empty); other non-200s throw. Property-signature verification is a documented follow-up.
 */
public final class Cip26Fetcher {

  /** The raw GitHub base for the cardano-token-registry mapping files. */
  public static final String DEFAULT_BASE =
      "https://raw.githubusercontent.com/cardano-foundation/cardano-token-registry/master/mappings/";

  private final HttpClient http;
  private final String baseUrl;

  public Cip26Fetcher() {
    this(HttpClient.newHttpClient(), DEFAULT_BASE);
  }

  public Cip26Fetcher(HttpClient http, String baseUrl) {
    this.http = Objects.requireNonNull(http, "http");
    this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl");
  }

  /** Fetch the registry entry for {@code subject} (base16 policyId‖assetName), or empty on 404. */
  public Optional<Cip26Entry> fetch(String subject) throws IOException, InterruptedException {
    HttpResponse<String> response =
        http.send(
            HttpRequest.newBuilder(URI.create(baseUrl + subject + ".json")).GET().build(),
            HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() == 200) {
      return Optional.of(Cip26Registry.parseEntry(response.body()));
    }
    if (response.statusCode() == 404) {
      return Optional.empty();
    }
    throw new IOException(
        "CIP-26 registry fetch failed for " + subject + ": HTTP " + response.statusCode());
  }

  /** Fetch the registry entry for an asset. */
  public Optional<Cip26Entry> fetch(AssetId asset) throws IOException, InterruptedException {
    return fetch(Cip26Registry.subjectOf(asset));
  }
}
