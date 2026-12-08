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
package com.zw3rk.bean.node.mithril;

/**
 * The {@code --mithril-mode} signing scope ({@code lode/plan/2026-12-05-mithril-additive-signing.md}
 * §2): which signed entity types the signer attempts, matched to what history the node holds.
 *
 * <ul>
 *   <li>{@link #SIGMA_ONLY} — sign {@code MithrilStakeDistribution} and {@code
 *       CardanoStakeDistribution} from the live epoch stake distribution ({@code σ}) only. Zero
 *       historical disk requirement, zero inductive trust beyond bootstrapping. The default on
 *       snapshot-booted or pruned ({@code --history-retention}) nodes.
 *   <li>{@link #FULL} — independently validate and sign all four entity types from genesis. The
 *       default on archival {@code [0, N]} nodes (no {@code --snapshot}, no {@code
 *       --history-retention}).
 *   <li>{@link #ADDITIVE} — explicit opt-in for pruned nodes: {@code CardanoTransactions} and
 *       {@code CardanoDatabase} v2 sign off certified Merkle frontiers at the snapshot height plus
 *       the blocks/chunks the node itself sealed since, instead of from-genesis history.
 * </ul>
 *
 * <p>An explicit {@code --mithril-mode} always wins; when it is absent the default follows the
 * node's history posture ({@link #defaultFor}). Per-entity {@code
 * cardano.bean.mithril.<entity>.mode} system properties still override the mode's default for that
 * one entity (see {@link MithrilEntityFlags#resolve(java.util.function.Function, MithrilMode)});
 * {@code MithrilStakeDistribution} is never turned off either way (plan §2 decision 5).
 */
public enum MithrilMode {
  /** {@code sigma-only}: the two stake-distribution entities, from live {@code σ} only. */
  SIGMA_ONLY("sigma-only"),
  /** {@code full}: all four entity types, independently validated from genesis. */
  FULL("full"),
  /** {@code additive}: all four, with the history-backed two chaining off certified frontiers. */
  ADDITIVE("additive");

  private final String wireName;

  MithrilMode(String wireName) {
    this.wireName = wireName;
  }

  /** The {@code --mithril-mode} spelling, e.g. {@code sigma-only}. */
  public String wireName() {
    return wireName;
  }

  /**
   * Parse {@code raw} (trimmed, case-insensitive). {@code null} or blank means "not given" and
   * returns {@code null} so the caller can apply {@link #defaultFor}; any other unrecognised value
   * fails fast — a typo must never silently sign a different entity set.
   */
  public static MithrilMode parse(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    return switch (raw.trim().toLowerCase(java.util.Locale.ROOT)) {
      case "sigma-only", "sigma_only" -> SIGMA_ONLY;
      case "full" -> FULL;
      case "additive" -> ADDITIVE;
      default ->
          throw new IllegalArgumentException(
              "--mithril-mode: sigma-only|full|additive, got: " + raw);
    };
  }

  /**
   * The mode when {@code --mithril-mode} is absent: {@link #FULL} on an archival {@code [0, N]}
   * node, {@link #SIGMA_ONLY} on a snapshot-booted or pruned one (the Dec-05 plan §2 defaults).
   *
   * @param snapshotBooted whether the node booted from a {@code --snapshot} state file
   * @param pruned whether {@code --history-retention} is set (anything is pruned; archival is the
   *     unset default — see {@code HistoryRetention})
   */
  public static MithrilMode defaultFor(boolean snapshotBooted, boolean pruned) {
    return snapshotBooted || pruned ? SIGMA_ONLY : FULL;
  }

  /**
   * Resolve {@code raw} against the node's history posture: an explicit value wins, otherwise
   * {@link #defaultFor}.
   */
  public static MithrilMode resolve(String raw, boolean snapshotBooted, boolean pruned) {
    MithrilMode parsed = parse(raw);
    return parsed != null ? parsed : defaultFor(snapshotBooted, pruned);
  }

  /**
   * This mode's default {@link MithrilEntityFlags.Mode} for {@code kind}: the value an explicit
   * per-entity {@code cardano.bean.mithril.<entity>.mode} property overrides.
   */
  public MithrilEntityFlags.Mode defaultFor(SignedEntityKind kind) {
    return switch (this) {
      case SIGMA_ONLY ->
          switch (kind) {
            case MITHRIL_STAKE_DISTRIBUTION, CARDANO_STAKE_DISTRIBUTION ->
                MithrilEntityFlags.Mode.SIGN;
            case CARDANO_DATABASE, CARDANO_TRANSACTIONS -> MithrilEntityFlags.Mode.OFF;
          };
      case FULL, ADDITIVE -> MithrilEntityFlags.Mode.SIGN;
    };
  }
}
