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
package com.zw3rk.bean.node.deploy;

import java.util.Arrays;
import java.util.List;

/**
 * Verdicts for the two snapshot-boot defects an operator must detect before trusting a node.
 *
 * <p>FEE-POT-UNDERCREDIT: a reward balance below the Koios figure for the same epoch is the #204
 * wedge (the first full withdrawal is rejected). SNAPSHOT-DATAHASH32: a tag-3 datum hash that does
 * not match Koios was stored by the pre-{@code tables-v2} reader (four host-order words copied
 * raw). Neither verdict writes to the node.
 */
public final class DeployGateCheck {

  /** What the operator prints, and what a re-seed decision hangs on. */
  public enum Status {
    AFFECTED,
    NOT_AFFECTED;

    /** The operator line: {@code AFFECTED} or {@code NOT AFFECTED}. */
    public String label() {
      return this == AFFECTED ? "AFFECTED" : "NOT AFFECTED";
    }
  }

  /** One stake credential: the node's reward balance against Koios for the same epoch. */
  public record RewardSample(String account, long nodeLovelace, long koiosLovelace) {}

  /** One transaction input: the datum hash the node serves against the Koios hash. */
  public record DatumSample(String txIn, String nodeHash, String koiosHash) {}

  private DeployGateCheck() {}

  /**
   * AFFECTED when any sampled balance is below Koios. Equal balances are NOT AFFECTED. A balance
   * above Koios is also AFFECTED: it is not the under-credit, but the node still does not match
   * the network. An empty sample list cannot clear the node.
   */
  public static Status rewards(List<RewardSample> samples) {
    if (samples == null || samples.isEmpty()) {
      return Status.AFFECTED;
    }
    for (RewardSample sample : samples) {
      if (sample.nodeLovelace() != sample.koiosLovelace()) {
        return Status.AFFECTED;
      }
    }
    return Status.NOT_AFFECTED;
  }

  /**
   * AFFECTED when any served datum hash differs from Koios, or when there is nothing to compare.
   * A sample with no hash on either side agrees (an output without a hash-form datum is healthy),
   * but if no sample carries a hash at all nothing was compared and the verdict is AFFECTED. A hash
   * on one side only differs. A match on every sample is NOT AFFECTED.
   */
  public static Status datumHashes(List<DatumSample> samples) {
    if (samples == null || samples.isEmpty()) {
      return Status.AFFECTED;
    }
    boolean compared = false;
    for (DatumSample sample : samples) {
      if (sample.nodeHash() == null && sample.koiosHash() == null) {
        continue; // agreed: no hash-form datum on either side
      }
      if (sample.nodeHash() == null
          || sample.koiosHash() == null
          || !sample.nodeHash().equalsIgnoreCase(sample.koiosHash())) {
        return Status.AFFECTED;
      }
      compared = true;
    }
    return compared ? Status.NOT_AFFECTED : Status.AFFECTED;
  }

  /** True when {@code served} is {@code expected} with each 8-byte word reversed. */
  public static boolean isWordSwapped(byte[] served, byte[] expected) {
    if (served == null || expected == null || served.length != 32 || expected.length != 32) {
      return false;
    }
    byte[] swapped = new byte[32];
    for (int word = 0; word < 4; word++) {
      for (int b = 0; b < 8; b++) {
        swapped[word * 8 + b] = served[word * 8 + (7 - b)];
      }
    }
    return Arrays.equals(swapped, expected);
  }
}
