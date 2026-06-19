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

import java.util.Map;
import java.util.OptionalLong;

/**
 * A Cardano network the sentry attaches to — a free-form {@code tag} (the analytics partition key,
 * e.g. {@code "preview"}, {@code "leios"}, {@code "my-devnet"}) plus its handshake {@code magic}
 * (the protocol id). The fleet can collect from <em>any</em> network, not just the three well-known
 * ones: every captured event is stamped with both the tag and the magic so a shared central store
 * keeps networks cleanly separated.
 *
 * @param tag the network's label (the grouping key carried on every event)
 * @param magic the network's handshake magic
 */
public record Network(String tag, long magic) {

  public static final Network PREVIEW = new Network("preview", 2L);
  public static final Network PREPROD = new Network("preprod", 1L);
  public static final Network MAINNET = new Network("mainnet", 764824073L);

  private static final Map<String, Network> KNOWN =
      Map.of("preview", PREVIEW, "preprod", PREPROD, "mainnet", MAINNET);

  /** A network with an explicit tag + magic (for leios / devnets / any other network). */
  public static Network of(String tag, long magic) {
    return new Network(tag.trim(), magic);
  }

  /** A well-known network by tag (preview/preprod/mainnet); throws if the tag is not known. */
  public static Network fromName(String tag) {
    Network known = KNOWN.get(tag.trim().toLowerCase());
    if (known == null) {
      throw new IllegalArgumentException(
          "unknown network '" + tag + "'; use Network.of(tag, magic) for a custom network");
    }
    return known;
  }

  /**
   * Resolve a configured network: an explicit {@code magic} pairs with any {@code tag}; otherwise
   * the tag must be a well-known one. This is what lets {@code network=leios network.magic=164}
   * collect a tagged custom network alongside the built-ins.
   */
  public static Network resolve(String tag, OptionalLong magic) {
    return magic.isPresent() ? of(tag, magic.getAsLong()) : fromName(tag);
  }

  /** Alias for {@link #tag()} — the lower-case wire/partition name carried on events. */
  public String wireName() {
    return tag;
  }
}
