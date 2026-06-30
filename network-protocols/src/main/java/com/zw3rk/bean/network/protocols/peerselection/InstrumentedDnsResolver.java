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
package com.zw3rk.bean.network.protocols.peerselection;

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.util.List;
import java.util.Objects;

/**
 * TP-1: a transparent decorator that times each {@link DnsResolver#resolve} and feeds the elapsed
 * time + outcome (resolved vs empty) into a {@link DnsResolveStats}. It is otherwise a pure
 * pass-through — the delegate's result list is returned unchanged (same reference) — so it can wrap
 * any layer of the resolver stack (raw, timed, or cached) without changing discovery behaviour.
 *
 * <p>Wrap the layer whose latency you want to observe: wrapping the live {@link SystemDnsResolver}
 * measures the real DNS round-trip, while wrapping a {@link CachingDnsResolver} measures the
 * cache-amortised latency the governor actually pays. The accumulated {@link #stats()} are read
 * periodically by a separate emit (wired elsewhere); this class never logs or does I/O.
 */
public final class InstrumentedDnsResolver implements DnsResolver {

  private final DnsResolver delegate;
  private final DnsResolveStats stats;

  /** Wrap {@code delegate}, recording into a fresh {@link DnsResolveStats}. */
  public InstrumentedDnsResolver(DnsResolver delegate) {
    this(delegate, new DnsResolveStats());
  }

  /** Wrap {@code delegate}, recording into the supplied (possibly shared) {@code stats}. */
  public InstrumentedDnsResolver(DnsResolver delegate, DnsResolveStats stats) {
    this.delegate = Objects.requireNonNull(delegate, "delegate");
    this.stats = Objects.requireNonNull(stats, "stats");
  }

  @Override
  public List<PeerAddress> resolve(RelayAccessPoint relay) {
    long startNanos = System.nanoTime();
    List<PeerAddress> result = delegate.resolve(relay);
    stats.record(System.nanoTime() - startNanos, !result.isEmpty());
    return result; // unchanged — same reference the delegate returned
  }

  /** The accumulated latency/outcome statistics, for periodic emit by the caller. */
  public DnsResolveStats stats() {
    return stats;
  }
}
