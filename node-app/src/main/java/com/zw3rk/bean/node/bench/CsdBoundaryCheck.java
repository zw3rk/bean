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
package com.zw3rk.bean.node.bench;

import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import com.zw3rk.bean.ledger.conway.StakeSnapshots;
import com.zw3rk.bean.node.mithril.Beacon;
import com.zw3rk.bean.node.mithril.CsdMessageBuilder;
import com.zw3rk.bean.node.mithril.CsdStakeSource;
import com.zw3rk.bean.node.mithril.PoolIdBech32;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The H1 check on the sigma-oracle soak cadence (plan section 8 item 10, S2b): when the replay
 * crosses the boundary INTO epoch {@code E+1} and a published {@code CardanoStakeDistribution(E)}
 * vector was supplied ({@code --csd-vector}), assert that bean's {@code mark} at that boundary
 * equals the published distribution pool for pool, and that the Mithril root over bean's mark
 * equals the root over the published distribution (and the certificate root, when {@code
 * --csd-root} is also given). Without it a future regression in the mark is caught only by a manual
 * long replay.
 *
 * <p>Read-only: it samples {@link StakeSnapshots#mark()} inside the boundary callback, the same
 * point and the same positive-stake rule the signer uses ({@code CsdStakeSource}), and never
 * touches what the soak validates. A boundary the replay never crosses asserts nothing ({@link
 * #asserted()} is false); a mismatch makes the soak exit non-zero.
 */
public final class CsdBoundaryCheck implements LedgerStateTracker.EpochBoundaryObserver {

  private static final System.Logger LOG = System.getLogger(CsdBoundaryCheck.class.getName());

  private final LedgerStateTracker tracker;
  private final long vectorEpoch;
  private final Map<String, Long> published;
  private final String publishedRoot;
  private final String certificateRoot;
  private Map<String, Object> result;

  CsdBoundaryCheck(
      LedgerStateTracker tracker,
      long vectorEpoch,
      Map<String, Long> publishedByPoolHex,
      String certificateRoot) {
    this.tracker = tracker;
    this.vectorEpoch = vectorEpoch;
    this.published = Map.copyOf(publishedByPoolHex);
    this.publishedRoot = rootOf(vectorEpoch, published);
    this.certificateRoot = certificateRoot;
  }

  /**
   * Load a {@code csd-<epoch>-stake-distribution.json} vector ({@code {"epoch":E,
   * "stake_distribution":{bech32:stake}}}); {@code certificateRoot} may be null.
   */
  static CsdBoundaryCheck load(Path vector, String certificateRoot, LedgerStateTracker tracker)
      throws IOException {
    // AD121: a wrong-shape vector is the declared IOException, not an NPE or ClassCastException.
    Object parsed;
    try {
      parsed = DiagnosticsJson.parse(Files.readString(vector));
    } catch (RuntimeException e) {
      throw new IOException("csd vector: unparseable JSON in " + vector + ": " + e, e);
    }
    if (!(parsed instanceof Map<?, ?> root)) {
      throw new IOException("csd vector: not a JSON object: " + vector);
    }
    if (!(root.get("epoch") instanceof Number epochNumber)) {
      throw new IOException("csd vector: missing or non-numeric \"epoch\": " + vector);
    }
    long epoch = epochNumber.longValue();
    if (!(root.get("stake_distribution") instanceof Map<?, ?> distribution)) {
      throw new IOException("csd vector: missing or non-object \"stake_distribution\": " + vector);
    }
    Map<String, Long> byHex = new HashMap<>();
    for (Map.Entry<?, ?> entry : distribution.entrySet()) {
      if (!(entry.getKey() instanceof String bech32) || !(entry.getValue() instanceof Number stake)) {
        throw new IOException("csd vector: bad stake_distribution entry " + entry.getKey());
      }
      byHex.put(
          PoolIdBech32.toPoolIdHex(bech32)
              .orElseThrow(() -> new IllegalArgumentException("undecodable pool id " + bech32)),
          stake.longValue());
    }
    return new CsdBoundaryCheck(tracker, epoch, byHex, certificateRoot);
  }

  /**
   * The Mithril root of {@code markByPoolHex} as the signer builds it, through the public {@link
   * CsdMessageBuilder} (never a second implementation of the leaf encoding).
   */
  static String rootOf(long vectorEpoch, Map<String, Long> markByPoolHex) {
    CsdStakeSource source =
        new CsdStakeSource() {
          @Override
          public boolean markReady(long enteringEpoch) {
            return true;
          }

          @Override
          public Optional<Map<String, Long>> markSnapshot(long enteringEpoch) {
            return Optional.of(markByPoolHex);
          }
        };
    return new CsdMessageBuilder(source)
        .entityParts(new Beacon.CardanoStakeDistribution(vectorEpoch))
        .part(ProtocolMessage.PartKey.CARDANO_STAKE_DISTRIBUTION_MERKLE_ROOT)
        .orElseThrow();
  }

  @Override
  public void onBoundary(long enteredEpoch, long slot, RewardsCalculator.Result update) {
    if (enteredEpoch != vectorEpoch + 1) {
      return;
    }
    StakeSnapshots snaps =
        tracker
            .ledgerState()
            .stakeSnapshots()
            .orElseThrow(() -> new IllegalStateException("no stake snapshots at the boundary"));
    Map<String, Long> bean = new HashMap<>();
    snaps
        .mark()
        .stakeByPool()
        .forEach(
            (pool, stake) -> {
              if (stake > 0) {
                bean.put(pool, stake);
              }
            });
    Map<String, Long> all = new TreeMap<>(bean);
    published.keySet().forEach(k -> all.putIfAbsent(k, null));
    List<String> mismatches = new ArrayList<>();
    for (String pool : all.keySet()) {
      if (!java.util.Objects.equals(bean.get(pool), published.get(pool))) {
        mismatches.add(pool + ": bean=" + bean.get(pool) + " published=" + published.get(pool));
      }
    }
    String beanRoot = bean.isEmpty() ? "(empty mark)" : rootOf(vectorEpoch, bean);
    boolean rootMatches =
        beanRoot.equals(publishedRoot)
            && (certificateRoot == null || beanRoot.equals(certificateRoot));
    Map<String, Object> r = new LinkedHashMap<>();
    r.put("enteredEpoch", enteredEpoch);
    r.put("vectorEpoch", vectorEpoch);
    r.put("beanPools", bean.size());
    r.put("publishedPools", published.size());
    r.put("mismatches", mismatches.size());
    r.put("firstMismatches", mismatches.subList(0, Math.min(10, mismatches.size())));
    r.put("beanRoot", beanRoot);
    r.put("publishedRoot", publishedRoot);
    r.put("certificateRoot", certificateRoot);
    r.put("passed", mismatches.isEmpty() && rootMatches);
    result = r;
    if ((boolean) r.get("passed")) {
      LOG.log(
          System.Logger.Level.INFO,
          "H1 GREEN: bean's mark entering "
              + enteredEpoch
              + " equals CSD("
              + vectorEpoch
              + ") for all "
              + bean.size()
              + " pools; root "
              + beanRoot);
    } else {
      LOG.log(
          System.Logger.Level.ERROR,
          "H1 RED: bean's mark entering "
              + enteredEpoch
              + " differs from CSD("
              + vectorEpoch
              + ") in "
              + mismatches.size()
              + " pool(s), root "
              + beanRoot
              + " vs "
              + publishedRoot
              + "; first: "
              + mismatches.subList(0, Math.min(5, mismatches.size())));
    }
  }

  /** Whether the replay crossed the boundary the vector is for. */
  public boolean asserted() {
    return result != null;
  }

  /** Crossed the boundary and bean's mark or root differed. */
  public boolean failed() {
    return result != null && !(boolean) result.get("passed");
  }

  /** The report fragment, or null when the boundary was never crossed. */
  public Map<String, Object> result() {
    return result;
  }
}
