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

/**
 * The peer-selection governor's targets — how many peers to hold at each tier. Mirrors {@code
 * PeerSelectionTargets} (ouroboros-network@1671947b, {@code PeerSelection/Governor/Types.hs}) with
 * the Cardano defaults from {@code Diffusion/Configuration.hs}.
 *
 * <p>{@code root} is one-sided (the governor grows toward it but never shrinks the root set to hit
 * it); {@code known}/{@code established}/{@code active} are two-sided. The big-ledger trio is
 * independent (total known peers = {@code known + knownBig}). Invariant (enforced here): {@code 0 ≤
 * active ≤ established ≤ known}, {@code root ≤ known}, with hard caps {@code active ≤ 100,
 * established ≤ 1000, known ≤ 10000} (same for the big-ledger tier).
 */
public record PeerSelectionTargets(
    int root,
    int known,
    int established,
    int active,
    int knownBig,
    int establishedBig,
    int activeBig) {

  private static final int MAX_ACTIVE = 100;
  private static final int MAX_ESTABLISHED = 1000;
  private static final int MAX_KNOWN = 10_000;

  public PeerSelectionTargets {
    requireSane("active", active, established, MAX_ACTIVE);
    requireSane("established", established, known, MAX_ESTABLISHED);
    requireRange("known", known, MAX_KNOWN);
    requireRange("root", root, known); // root ≤ known
    requireSane("activeBig", activeBig, establishedBig, MAX_ACTIVE);
    requireSane("establishedBig", establishedBig, knownBig, MAX_ESTABLISHED);
    requireRange("knownBig", knownBig, MAX_KNOWN);
  }

  /**
   * Caught-up (Praos "deadline") relay defaults: 60 root / 150 known / 30 established / 20 active,
   * plus 15/10/5 big-ledger. The steady-state operating point.
   */
  public static PeerSelectionTargets defaultDeadline() {
    return new PeerSelectionTargets(60, 150, 30, 20, 15, 10, 5);
  }

  /**
   * Bulk-sync / Genesis defaults: 0 root / 150 known / 10 established / 5 active, leaning on the
   * big-ledger tier (100/40/30) — during sync that is where blocks come from.
   */
  public static PeerSelectionTargets defaultSync() {
    return new PeerSelectionTargets(0, 150, 10, 5, 100, 40, 30);
  }

  /** This target with {@code active} replaced (used by churn). */
  public PeerSelectionTargets withActive(int newActive) {
    return new PeerSelectionTargets(
        root, known, established, newActive, knownBig, establishedBig, activeBig);
  }

  /** This target with {@code established} replaced (used by churn). */
  public PeerSelectionTargets withEstablished(int newEstablished) {
    return new PeerSelectionTargets(
        root, known, newEstablished, active, knownBig, establishedBig, activeBig);
  }

  /** This target with {@code known} replaced (used by churn). */
  public PeerSelectionTargets withKnown(int newKnown) {
    return new PeerSelectionTargets(
        root, newKnown, established, active, knownBig, establishedBig, activeBig);
  }

  private static void requireSane(String field, int value, int upper, int cap) {
    if (value < 0 || value > upper || value > cap) {
      throw new IllegalArgumentException(
          field + "=" + value + " must satisfy 0 ≤ value ≤ " + upper + " and ≤ " + cap);
    }
  }

  private static void requireRange(String field, int value, int upper) {
    if (value < 0 || value > upper) {
      throw new IllegalArgumentException(
          field + "=" + value + " must satisfy 0 ≤ value ≤ " + upper);
    }
  }
}
