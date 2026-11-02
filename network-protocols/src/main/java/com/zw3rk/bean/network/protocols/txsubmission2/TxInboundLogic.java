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

import java.security.SecureRandom;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * The tx-submission inbound logic every {@link TxSubmission2Server} of this process runs, with the
 * V2 policy and the registry its sessions share.
 *
 * <p><b>Why process-wide.</b> V2's tx table and tiers are shared across all inbound sessions by
 * design (one {@code SharedTxStateVar} per node, ouroboros-network {@code 2f1c154f} {@code
 * Inbound/V2/Registry.hs}), and the version is one node setting. The responders are built at many
 * sites (relay accept loop, outbound duplex, relay backhaul), so the boot installs the selection
 * once ({@link #install}) and each server reads it at construction, as the {@code
 * -Dcardano.bean.txsub2.ingest.pipeline} flag is read. Until installed it is {@link #v1()}, bean's
 * inbound as it was.
 *
 * @param version the logic
 * @param registry the V2 sessions' shared state; {@code null} for {@link
 *     TxSubmissionLogicVersion#V1}
 * @param initDelayNanos a V2 session's wait before its first request
 */
public record TxInboundLogic(
    TxSubmissionLogicVersion version, TxInboundV2Registry registry, long initDelayNanos) {

  private static volatile TxInboundLogic installed = v1();

  public TxInboundLogic {
    Objects.requireNonNull(version, "version");
    if (version == TxSubmissionLogicVersion.V2) {
      Objects.requireNonNull(registry, "a V2 logic needs its registry");
    }
    if (initDelayNanos < 0) {
      throw new IllegalArgumentException("initDelayNanos must be >= 0");
    }
  }

  /** Bean's pre-w44 inbound. */
  public static TxInboundLogic v1() {
    return new TxInboundLogic(TxSubmissionLogicVersion.V1, null, 0);
  }

  /** The V2 inbound with {@code policy}, a fresh registry, and {@code localRoot} as the roots. */
  public static TxInboundLogic v2(TxInboundV2Policy policy, Predicate<String> localRoot) {
    return new TxInboundLogic(
        TxSubmissionLogicVersion.V2,
        new TxInboundV2Registry(policy, System::nanoTime, new SecureRandom().nextLong(), localRoot),
        policy.initDelayNanos());
  }

  /** The logic for {@code version}: {@link #v1()} or {@link #v2}. */
  public static TxInboundLogic of(
      TxSubmissionLogicVersion version, TxInboundV2Policy policy, Predicate<String> localRoot) {
    return version == TxSubmissionLogicVersion.V2 ? v2(policy, localRoot) : v1();
  }

  /** Install the process's logic (boot). Servers built afterwards run it. */
  public static void install(TxInboundLogic logic) {
    installed = Objects.requireNonNull(logic, "logic");
  }

  /** The installed logic ({@link #v1()} until {@link #install}). */
  public static TxInboundLogic installed() {
    return installed;
  }
}
