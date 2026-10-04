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

import java.lang.System.Logger.Level;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * The one place the signer's STM lottery parameters are chosen (plan §3 M2, §9 ruling): {@link
 * SeedPartsProvider#lotteryParams} (protocol-configuration at {@code signingEpoch - 1}) first, the
 * legacy {@code /epoch-settings} value only when the aggregator has no such configuration (a 404,
 * or an error). On mainnet the two are equal (k, m, phi_f has been constant across epochs 658-660),
 * so the legacy signing path is byte-for-byte unchanged there; they differ only when a parameter
 * change is scheduled, which is exactly when the legacy source is wrong.
 *
 * <p>A present value for an epoch never changes, so it is memoised; a miss or failure is not
 * retried for {@link #RETRY_NANOS}, so a 404-only aggregator is asked once a minute, not every
 * tick. Safe for the loop thread and the entity worker to share.
 */
final class LotteryParamsSource {

  private static final System.Logger LOG = System.getLogger(LotteryParamsSource.class.getName());

  /** How long a failed or empty lookup suppresses a re-ask for the same epoch. */
  static final long RETRY_NANOS = 60_000_000_000L;

  private record Hit(long epoch, SignerAggregatorClient.ProtocolParams params) {}

  private record Miss(long epoch, long atNanos) {}

  private final SeedPartsProvider provider;
  private final LongSupplier nanoClock;
  private volatile Hit hit;
  private volatile Miss miss;
  private volatile long warnedEpoch = Long.MIN_VALUE;

  LotteryParamsSource(SeedPartsProvider provider) {
    this(provider, System::nanoTime);
  }

  LotteryParamsSource(SeedPartsProvider provider, LongSupplier nanoClock) {
    this.provider = provider;
    this.nanoClock = nanoClock;
  }

  /** The lottery parameters for signing at {@code signingEpoch}; {@code legacy} when none known. */
  SignerAggregatorClient.ProtocolParams forEpoch(
      long signingEpoch, SignerAggregatorClient.ProtocolParams legacy) {
    if (signingEpoch < 1) {
      return legacy;
    }
    Hit h = hit;
    if (h != null && h.epoch() == signingEpoch) {
      return h.params();
    }
    Miss m = miss;
    long now = nanoClock.getAsLong();
    if (m != null && m.epoch() == signingEpoch && now - m.atNanos() < RETRY_NANOS) {
      return legacy;
    }
    try {
      Optional<SignerAggregatorClient.ProtocolParams> p = provider.lotteryParams(signingEpoch);
      if (p.isPresent()) {
        hit = new Hit(signingEpoch, p.get());
        miss = null;
        return p.get();
      }
      if (warnedEpoch != signingEpoch) {
        warnedEpoch = signingEpoch;
        LOG.log(
            Level.WARNING,
            () ->
                "mithril: no protocol-configuration("
                    + (signingEpoch - 1)
                    + ") (404) — using the /epoch-settings parameters for the lottery");
      }
    } catch (RuntimeException e) {
      LOG.log(
          Level.WARNING,
          () ->
              "mithril: protocol-configuration("
                  + (signingEpoch - 1)
                  + ") unavailable ("
                  + e
                  + ") — using the /epoch-settings parameters for the lottery this minute");
    }
    miss = new Miss(signingEpoch, now);
    return legacy;
  }
}
