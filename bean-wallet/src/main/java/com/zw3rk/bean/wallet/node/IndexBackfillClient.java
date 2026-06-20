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
package com.zw3rk.bean.wallet.node;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Backfills the wallet's transaction-history gap from a {@code bean-index} over its Kupo-compatible
 * HTTP API (ADR-0011 — the index's first internal consumer). When the wallet has been offline it
 * may miss outputs to its addresses; rather than re-scan the chain it asks an index that already
 * tracks every output: {@code GET /matches/{address}} returns the address's match history
 * (created/spent), which the wallet merges into {@link
 * com.zw3rk.bean.wallet.state.TxHistory}.
 *
 * <p>This is a plain HTTP client: {@code bean-wallet} cannot compile-depend on {@code bean-index}
 * (that is an upward module edge), so the coupling is over the wire, not the classpath.
 */
public final class IndexBackfillClient {

  private final HttpClient http;
  private final String baseUrl;

  public IndexBackfillClient(String baseUrl) {
    this(baseUrl, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
  }

  IndexBackfillClient(String baseUrl, HttpClient http) {
    String b = Objects.requireNonNull(baseUrl, "baseUrl");
    this.baseUrl = b.endsWith("/") ? b.substring(0, b.length() - 1) : b;
    this.http = http;
  }

  /**
   * The current <em>unspent</em> outputs at {@code bech32Address} known to the index. (Backfill
   * fills the wallet's UTxO set; spent matches are filtered out — {@link #matchesAt} returns the
   * full lifecycle if the caller wants history.)
   */
  public List<BackfilledMatch> unspentAt(String bech32Address)
      throws IOException, InterruptedException {
    List<BackfilledMatch> out = new ArrayList<>();
    for (BackfilledMatch m : matchesAt(bech32Address)) {
      if (!m.spent()) {
        out.add(m);
      }
    }
    return out;
  }

  /**
   * Every match (created, possibly spent) at {@code bech32Address}, per the index's {@code
   * /matches}.
   */
  public List<BackfilledMatch> matchesAt(String bech32Address)
      throws IOException, InterruptedException {
    HttpRequest req =
        HttpRequest.newBuilder(URI.create(baseUrl + "/matches/" + bech32Address))
            .header("Accept", "application/json")
            .GET()
            .build();
    HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
    if (resp.statusCode() != 200) {
      throw new IOException(
          "bean-index returned HTTP " + resp.statusCode() + " for " + bech32Address);
    }
    return parseMatches(resp.body());
  }

  /** Parse a Kupo {@code /matches} JSON array into {@link BackfilledMatch} records. */
  static List<BackfilledMatch> parseMatches(String json) {
    Object root = IndexJson.parse(json);
    if (!(root instanceof List<?> arr)) {
      return List.of();
    }
    List<BackfilledMatch> out = new ArrayList<>(arr.size());
    for (Object o : arr) {
      if (o instanceof Map<?, ?> m) {
        out.add(toMatch(m));
      }
    }
    return out;
  }

  private static BackfilledMatch toMatch(Map<?, ?> m) {
    String txId = str(m.get("transaction_id"));
    long outputIndex = asLong(m.get("output_index"));
    String address = str(m.get("address"));
    long coin = m.get("value") instanceof Map<?, ?> v ? asLong(v.get("coins")) : 0L;
    long createdSlot = m.get("created_at") instanceof Map<?, ?> c ? asLong(c.get("slot_no")) : 0L;
    boolean spent = m.get("spent_at") != null;
    return new BackfilledMatch(txId, outputIndex, address, coin, createdSlot, spent);
  }

  private static String str(Object o) {
    return o == null ? null : o.toString();
  }

  private static long asLong(Object o) {
    return o instanceof Number n ? n.longValue() : 0L;
  }

  /** One output the index reported for an address — enough to rebuild the wallet's UTxO/history. */
  public record BackfilledMatch(
      String transactionId,
      long outputIndex,
      String address,
      long coin,
      long createdSlot,
      boolean spent) {}
}
