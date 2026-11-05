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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSource;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSources;
import com.zw3rk.bean.node.NetworkTarget;
import java.util.ArrayList;
import java.util.List;

/**
 * Resolves the peers the EB tx closure may be fetched from: the {@code --target} primary, then the
 * {@code --peers} roots, then whatever {@link #CLOSURE_PEERS_PROPERTY} names.
 *
 * <p><b>Why the system property.</b> On the magic-164 producer {@code --target} and {@code --peers}
 * are the SAME host, so deriving sources from the existing options alone collapses back to one and
 * buys nothing — which is precisely the configuration that lost EB {@code 9db9c96f625f} on
 * 2026-08-25. The property is the operator's lever to name a genuinely independent second source
 * (bean's own fly relay, another testnet node) without a new {@code NodeConfig} field. It follows
 * the {@code -Dcardano.bean.leios.*} convention the leios supervisor already uses.
 *
 * <p>Format: comma-separated {@code host:port} or {@code host:port:magic}; the magic defaults to
 * the target's. <b>Every parse failure is skipped, never thrown</b> — this feeds the fold path, and
 * a typo in an operator flag must cost one source, not the node.
 */
public final class LeiosClosureSourceResolver {

  private static final System.Logger LOG =
      System.getLogger(LeiosClosureSourceResolver.class.getName());

  /** Comma-separated extra closure peers: {@code host:port} or {@code host:port:magic}. */
  public static final String CLOSURE_PEERS_PROPERTY = "cardano.bean.leios.closure.peers";

  /**
   * Demote {@code --target} off rung 1 of the closure ladder, so the first configured peer leads.
   *
   * <p>The ladder always dialled {@code --target} first because it is the chain-follow peer, not
   * because it is a good closure source. Measured on magic-164 (2026-09-01), it serves the
   * announced EB 1-21% of the time at announce+0..2s while {@code 63.182.190.184} serves 63-88% at
   * the same instant, so 682 of 865 first attempts went to the one source that cannot answer early
   * and came back {@code EB_MISMATCH}. The target stays on the ladder — it is genuinely good later
   * (89% at announce+3..4s) — just not on the rung that fires first.
   *
   * <p>OFF by default: this reorders live fetch traffic, so it stays opt-in until measured.
   */
  public static final String TARGET_LAST_PROPERTY = "cardano.bean.leios.closure.targetLast";

  private LeiosClosureSourceResolver() {}

  /** Resolve from the live system properties. */
  public static LeiosClosureSources resolve(NetworkTarget target, List<String> peerRoots) {
    return resolve(
        target,
        peerRoots,
        System.getProperty(CLOSURE_PEERS_PROPERTY),
        Boolean.getBoolean(TARGET_LAST_PROPERTY));
  }

  /** Resolve with an explicit property value (the testable form), target first as always. */
  public static LeiosClosureSources resolve(
      NetworkTarget target, List<String> peerRoots, String propertyValue) {
    return resolve(target, peerRoots, propertyValue, false);
  }

  /** Resolve, optionally demoting {@code --target} — see {@link #TARGET_LAST_PROPERTY}. */
  public static LeiosClosureSources resolve(
      NetworkTarget target, List<String> peerRoots, String propertyValue, boolean targetLast) {
    List<LeiosClosureSource> extras = new ArrayList<>();
    if (peerRoots != null) {
      for (String root : peerRoots) {
        addIfParsed(extras, root, target.magic());
      }
    }
    if (propertyValue != null) {
      for (String spec : propertyValue.split(",")) {
        addIfParsed(extras, spec, target.magic());
      }
    }
    // Peerless (magic-only, no upstream): no target source — the host is null and would NPE the
    // record. The ladder then holds only the configured peers / property peers (possibly none: a
    // sole-producer devnet forges its own EBs and fetches none; the sweep over no sources is a
    // legitimate miss, surfaced by the sources-size log line below). A record equals(null) is
    // false, so the targetLast comparisons below stay safe with a null targetSource.
    LeiosClosureSource targetSource =
        target.isPeerless()
            ? null
            : new LeiosClosureSource(target.host(), target.port(), target.magic());
    LeiosClosureSources sources = null;
    if (targetLast) {
      // Promote the first source that is NOT the target. It is not enough to promote extras[0]:
      // --peers routinely repeats --target (the darwin-2 case), so extras[0] IS the target and
      // promoting it demotes nothing — deployed 2026-09-01, measured, order unchanged. `of`
      // de-duplicates in order, so appending the target and re-listing every extra is safe.
      LeiosClosureSource promoted = null;
      for (LeiosClosureSource extra : extras) {
        if (!extra.equals(targetSource)) {
          promoted = extra;
          break;
        }
      }
      if (promoted != null) {
        // Strip the target out of the middle before appending it. `of` de-duplicates on FIRST
        // occurrence, so leaving it in `extras` would pin it to whatever rung --peers gave it
        // (rung 2 on darwin-2) and the later append would be swallowed as the duplicate.
        List<LeiosClosureSource> rest = new ArrayList<>();
        for (LeiosClosureSource extra : extras) {
          if (!extra.equals(targetSource)) {
            rest.add(extra);
          }
        }
        if (targetSource != null) {
          rest.add(targetSource);
        }
        sources = LeiosClosureSources.of(promoted, rest);
      }
      // else: every source IS the target — keep it primary rather than leaving the ladder empty.
    }
    if (sources == null) {
      sources =
          targetSource == null
              ? LeiosClosureSources.of(extras)
              : LeiosClosureSources.of(targetSource, extras);
    }
    if (sources.size() == 1) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 Leios closure fetch has ONE source ("
              + sources.all().getFirst()
              + "). A single transient miss then folds a CertRB body-only and diverges the ledger"
              + " (2026-08-25, EB 9db9c96f625f). Name a second peer with -D"
              + CLOSURE_PEERS_PROPERTY
              + "=host:port.");
    } else {
      LOG.log(
          System.Logger.Level.INFO,
          "🌿 Leios closure fetch sources (primary first): " + sources.all());
    }
    return sources;
  }

  private static void addIfParsed(List<LeiosClosureSource> into, String spec, long defaultMagic) {
    LeiosClosureSource parsed = parse(spec, defaultMagic);
    if (parsed != null) {
      into.add(parsed);
    }
  }

  /** {@code host:port[:magic]} → a source, or {@code null} when the spec is unusable. */
  static LeiosClosureSource parse(String spec, long defaultMagic) {
    if (spec == null) {
      return null;
    }
    String trimmed = spec.trim();
    if (trimmed.isEmpty()) {
      return null;
    }
    String[] parts = trimmed.split(":");
    if (parts.length < 2 || parts.length > 3 || parts[0].isBlank()) {
      return null;
    }
    try {
      int port = Integer.parseInt(parts[1].trim());
      if (port < 1 || port > 65_535) {
        return null;
      }
      long magic = parts.length == 3 ? Long.parseLong(parts[2].trim()) : defaultMagic;
      return new LeiosClosureSource(parts[0].trim(), port, magic);
    } catch (NumberFormatException malformed) {
      return null;
    }
  }
}
