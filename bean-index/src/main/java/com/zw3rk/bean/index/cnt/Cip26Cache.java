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

import com.zw3rk.bean.ledger.conway.AssetId;
import java.io.IOException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A fail-closed, in-memory cache over the off-chain CIP-26 token registry ({@link Cip26Fetcher}).
 *
 * <p>The registry lives off-chain (a GitHub repo of {@code subject.json} files), so a live HTTP
 * fetch must never sit in a request path or throw into it. This splits the two: {@link #lookup} is
 * <b>non-blocking</b> (a pure map read — what the explorer/asset endpoint calls), while {@link
 * #refresh} performs the fetch out of band and is <b>fail-closed</b> — a 404 caches "no entry", and
 * any transport/HTTP error is swallowed and treated as "absent" (never propagated). Both a positive
 * and a negative result are cached, so a missing token isn't re-fetched on every lookup.
 */
public final class Cip26Cache {

  /** The fetch backend — {@link Cip26Fetcher} in production, a stub in tests. */
  @FunctionalInterface
  public interface Source {
    Optional<Cip26Entry> fetch(AssetId asset) throws IOException, InterruptedException;
  }

  private final Source source;
  // subject (base16 policyId‖assetName) → cached result; Optional.empty() == negatively cached.
  private final ConcurrentHashMap<String, Optional<Cip26Entry>> cache = new ConcurrentHashMap<>();

  public Cip26Cache(Source source) {
    this.source = Objects.requireNonNull(source, "source");
  }

  /** Back the cache with the live registry fetcher. */
  public Cip26Cache(Cip26Fetcher fetcher) {
    this(Objects.requireNonNull(fetcher, "fetcher")::fetch);
  }

  /**
   * Non-blocking: the cached entry for {@code asset}, or empty if uncached or negatively cached.
   */
  public Optional<Cip26Entry> lookup(AssetId asset) {
    return cache.getOrDefault(Cip26Registry.subjectOf(asset), Optional.empty());
  }

  /** Whether {@code asset} has been resolved (positively or negatively) — i.e. won't re-fetch. */
  public boolean isCached(AssetId asset) {
    return cache.containsKey(Cip26Registry.subjectOf(asset));
  }

  /** Seed the cache directly (a registry snapshot or a test) — no network. */
  public void put(AssetId asset, Cip26Entry entry) {
    cache.put(Cip26Registry.subjectOf(asset), Optional.of(Objects.requireNonNull(entry, "entry")));
  }

  /**
   * Fetch + cache out of band. Fail-closed: a 404 caches absence; any {@link IOException} (incl. a
   * non-200/404 HTTP status) or interruption is swallowed and cached as absent. Never throws.
   * Returns the resolved entry (empty when absent or on failure).
   */
  public Optional<Cip26Entry> refresh(AssetId asset) {
    String subject = Cip26Registry.subjectOf(asset);
    try {
      Optional<Cip26Entry> result = source.fetch(asset);
      cache.put(subject, result);
      return result;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      cache.putIfAbsent(subject, Optional.empty());
      return Optional.empty();
    } catch (IOException e) {
      cache.putIfAbsent(subject, Optional.empty());
      return Optional.empty();
    }
  }
}
