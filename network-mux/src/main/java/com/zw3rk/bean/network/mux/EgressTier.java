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
package com.zw3rk.bean.network.mux;

/**
 * The tiers scheduled egress ranks a connection in, served first to last: local roots head the
 * cascade, partners follow, then a big-ledger pool's relay with credit, any other peer with credit,
 * and at zero credit the rest. Mirrors ouroboros-network's {@code Tier} ({@code
 * network-mux/src/Network/Mux/Types.hs:343} at {@code 2f1c154f}); the order of the constants is the
 * queue order, and {@link #number()} is upstream's {@code tierNumber}.
 *
 * <p>A connection without a rank rule queues at {@link #UNRANKED_NUMBER}, after every tier.
 */
public enum EgressTier {
  /** A configured local root (bean: a configured topology peer or an authenticated own relay). */
  LOCAL_ROOT("localRoot"),
  /** A duplex peer hot both ways for the tenure threshold, with credit in its own bucket. */
  PARTNER("partner"),
  /** A big-ledger pool's relay (IP match, port ignored) with credit in the pool's bucket. */
  POOL("pool"),
  /** Any other peer with credit in its own bucket (locked for the stranger lock first). */
  STRANGER("stranger"),
  /** No credit: served only from what the tiers above leave idle. */
  REST("rest");

  /** Where a connection without a rank rule queues: after every tier (upstream's maxBound). */
  public static final int UNRANKED_NUMBER = 255;

  private static final EgressTier[] VALUES = values();

  private final String label;

  EgressTier(String label) {
    this.label = label;
  }

  /** The tier's place in the queue, lower first. */
  public int number() {
    return ordinal();
  }

  /** Upstream's {@code tierName}: the label the counters and the boot log use. */
  public String label() {
    return label;
  }

  /** The tier at a queue place, or {@code null} for the unranked place or any other number. */
  public static EgressTier ofNumber(int n) {
    return n >= 0 && n < VALUES.length ? VALUES[n] : null;
  }

  /** The label of a queue place: its tier's, {@code "unranked"}, or {@code "tier<n>"}. */
  public static String labelOf(int n) {
    EgressTier t = ofNumber(n);
    if (t != null) {
      return t.label;
    }
    return n == UNRANKED_NUMBER ? "unranked" : "tier" + n;
  }
}
