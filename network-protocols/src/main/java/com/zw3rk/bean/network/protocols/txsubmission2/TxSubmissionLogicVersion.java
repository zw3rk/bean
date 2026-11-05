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
package com.zw3rk.bean.network.protocols.txsubmission2;

import java.util.Locale;

/**
 * Which tx-submission inbound logic a node runs: cardano-node's {@code TxSubmissionLogicVersion}
 * config key (ouroboros-network {@code 2f1c154f} {@code Inbound/V2/Types.hs}; cardano-node {@code
 * b004fe0c} {@code POM.hs:437}). Upstream's default when the key is absent is {@link #V1} ({@code
 * POM.hs:873}). rc-2026w44's published testnet config sets {@link #V2} (ouroboros-leios {@code
 * 12998e99} {@code testnet/config/config.json:159}).
 *
 * <p>{@link #V1} is bean's inbound as it was before w44 (the serial or opt-in pipelined pull of
 * {@link TxSubmission2Server}). {@link #V2} is {@link TxSubmission2InboundV2}.
 */
public enum TxSubmissionLogicVersion {
  V1,
  V2;

  /** The config key. */
  public static final String CONFIG_KEY = "TxSubmissionLogicVersion";

  /** Upstream's default when the key is absent ({@code POM.hs:873}). */
  public static final TxSubmissionLogicVersion UPSTREAM_DEFAULT = V1;

  /** The config value: {@code TxSubmissionLogicV1} or {@code TxSubmissionLogicV2}. */
  public String configValue() {
    return "TxSubmissionLogic" + name();
  }

  /**
   * Parse the config value ({@code TxSubmissionLogicV1}, {@code TxSubmissionLogicV2}) or the short
   * form ({@code v1}, {@code v2}), case-insensitively.
   *
   * @throws IllegalArgumentException for anything else
   */
  public static TxSubmissionLogicVersion parse(String value) {
    String v = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    if (v.startsWith("txsubmissionlogic")) {
      v = v.substring("txsubmissionlogic".length());
    }
    return switch (v) {
      case "v1" -> V1;
      case "v2" -> V2;
      default ->
          throw new IllegalArgumentException(
              "unknown TxSubmissionLogicVersion '"
                  + value
                  + "' (expected TxSubmissionLogicV1 or TxSubmissionLogicV2)");
    };
  }
}
