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
package com.zw3rk.bean.node;

import java.nio.file.Path;
import java.util.Optional;

/**
 * Network-scopes the producer's telemetry-CSV paths so two producers (e.g. preview + preprod) on
 * the same host never intermix their forge metrics into one file.
 *
 * <p>Pure policy, no I/O — so it is unit-testable without touching the filesystem. The rule, given
 * a base default filename like {@code forge-metrics.csv} and the node's {@code --network}:
 *
 * <ul>
 *   <li>An explicit {@code -D} override (e.g. {@code -Dbean.forge.csv=...}), when present and
 *       non-blank, wins <b>verbatim</b> — the operator's choice is authoritative.
 *   <li>Otherwise the network is spliced in before the extension: {@code forge-metrics.csv} →
 *       {@code forge-metrics-preview.csv}. This makes the default correct on a shared host with no
 *       launch-arg change.
 *   <li>A blank/unknown network falls back to the bare base filename (never {@code
 *       forge-metrics-.csv}).
 * </ul>
 */
public final class MetricsCsvPath {

  private MetricsCsvPath() {}

  /**
   * Resolve the CSV path. {@code override} is the value of the file's {@code -D} system property
   * (if any); {@code network} is the node's {@code --network} (preview/preprod/mainnet); {@code
   * baseFilename} is the unscoped default (e.g. {@code forge-metrics.csv}).
   */
  public static Path resolve(Optional<String> override, String network, String baseFilename) {
    // 1. An explicit, non-blank -D override is authoritative (verbatim).
    String explicit = override.map(String::trim).filter(s -> !s.isEmpty()).orElse(null);
    if (explicit != null) {
      return Path.of(explicit);
    }
    // 2. No network ⇒ keep the bare filename (defensive; avoids "forge-metrics-.csv").
    if (network == null || network.isBlank()) {
      return Path.of(baseFilename);
    }
    return Path.of(scopedFilename(baseFilename, network.trim()));
  }

  /**
   * Convenience over {@link #resolve}: read the {@code -D} override from the system property {@code
   * propertyKey} itself. Kept separate so {@link #resolve} stays pure and side-effect-free for
   * tests.
   */
  public static Path fromProperty(String propertyKey, String network, String baseFilename) {
    return resolve(Optional.ofNullable(System.getProperty(propertyKey)), network, baseFilename);
  }

  /**
   * The sibling telemetry CSV in the <b>same directory</b> as an already-resolved metrics path,
   * network-scoped from {@code siblingBaseFilename}: e.g. {@code forge-metrics-preview.csv} →
   * {@code forge-restarts-preview.csv}. Mirrors how {@code forge-metrics.R} derives the diffusion/
   * outcomes/restarts siblings from the metrics path, so the file bean writes is the one R reads.
   *
   * <p>Pure (no I/O). {@code resolved} is the output of {@link #resolve}/{@link #fromProperty}; its
   * parent directory (which an explicit {@code -D} override may set) is preserved.
   */
  public static Path sibling(Path resolved, String network, String siblingBaseFilename) {
    // The bare, network-scoped sibling filename (relative); reuse resolve's scoping/blank-network
    // rules so we never emit "forge-restarts-.csv".
    Path scoped = resolve(Optional.empty(), network, siblingBaseFilename);
    Path parent = resolved.getParent();
    return parent == null ? scoped : parent.resolve(scoped);
  }

  /** Splice {@code -<network>} before the final extension ({@code a.csv} → {@code a-net.csv}). */
  private static String scopedFilename(String baseFilename, String network) {
    int dot = baseFilename.lastIndexOf('.');
    if (dot < 0) {
      return baseFilename + "-" + network; // no extension
    }
    return baseFilename.substring(0, dot) + "-" + network + baseFilename.substring(dot);
  }
}
