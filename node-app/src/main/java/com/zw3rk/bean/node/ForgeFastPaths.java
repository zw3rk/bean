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

import com.zw3rk.bean.node.forge.ForgeBodyPrebuild;
import com.zw3rk.bean.node.forge.ForgePendingWait;
import com.zw3rk.bean.node.forge.ForgePhaseTimers;
import com.zw3rk.bean.node.forge.ForgeReconcileWait;
import com.zw3rk.bean.node.forge.ForgeTxFacts;

/**
 * The one-line boot summary of the producer's forge fast paths. Every verdict is read from the
 * object or predicate the wiring itself acts on ({@link ForgeBodyPrebuild#enabled()}, {@link
 * ForgePendingWait#active(long)}, {@link ForgePhaseTimers#enabled()}), so the line cannot say "on"
 * for a path the wiring left off. A path that is off prints {@code off(<reason>)}; an operator
 * reads the line once at boot instead of inferring it from a missing speed-up.
 */
final class ForgeFastPaths {

  private ForgeFastPaths() {}

  /**
   * The summary line.
   *
   * @param body the production body supplier and its pre-build, as the wiring built them
   * @param configuredPrebuildMs the lead the wiring passed to {@code productionForgeBody}
   * @param mempoolPresent whether the body supplier has a mempool
   * @param scheduleProvided whether a leadership schedule provider exists: the pre-build trigger
   *     ({@code ProducerService.prebuildNextLeaderSlot}) does nothing without one
   * @param pendingWaitMs the bound the pending-block gate was wired with
   * @param poisonBenchWired whether the producer has a poison bench at all
   * @param poisonBenchEnforcing whether the bench filter is in the body build
   * @param spinToBoundary {@code --forge-spin-to-boundary}
   * @param spinPreBoundaryMs {@code --forge-spin-pre-boundary-ms}
   * @param reconcileWaitMs the bound of the E27 mempool-reconcile wait (0 = off)
   */
  static String line(
      ProducerWiring.ForgeBody body,
      long configuredPrebuildMs,
      boolean mempoolPresent,
      boolean scheduleProvided,
      long pendingWaitMs,
      boolean poisonBenchWired,
      boolean poisonBenchEnforcing,
      boolean spinToBoundary,
      long spinPreBoundaryMs,
      long reconcileWaitMs) {
    String prebuild =
        body.prebuild().enabled()
            ? "on("
                + body.prebuild().prebuildMs()
                + "ms, schedule="
                + (scheduleProvided ? "yes" : "none")
                + ")"
            : "off("
                + (!mempoolPresent ? "no mempool" : "prebuildMs=" + configuredPrebuildMs)
                + ")";
    String pendingWait =
        ForgePendingWait.active(pendingWaitMs)
            ? "on(" + pendingWaitMs + "ms)"
            : "off(waitForPendingMs=" + pendingWaitMs + ")";
    String poison =
        poisonBenchEnforcing
            ? "on"
            : "off(" + (poisonBenchWired ? "monitor only" : "no bench") + ")";
    // The EB pre-build is on only when the wiring built an EbPrebuilder (flag set, Leios producer)
    // on top of an enabled body pre-build, which carries it.
    String ebPrebuild =
        body.ebPrebuild() != null && body.prebuild().enabled()
            ? "on"
            : "off("
                + (!body.prebuild().enabled()
                    ? "no prebuild"
                    : !ForgeBodyPrebuild.ebPrebuildConfigured() ? "prebuildEb=false" : "no leios")
                + ")";
    // Item 4a: the re-arm needs the pre-build, the flag, and the mempool's reconcile signal; the
    // verdict is the object's own predicate.
    String rearm =
        body.prebuild().rearmActive()
            ? "on"
            : "off("
                + (!body.prebuild().enabled()
                    ? "no prebuild"
                    : !ForgeBodyPrebuild.rearmConfigured() ? "prebuildRearm=false" : "no signal")
                + ")";
    // Item 3: shadow compares a speculative build with the real forge and never forges it. A
    // configured `on` is reported as what runs: nothing forges the speculative body yet.
    // The speculative build is wired when a shadow exists and the follow paths' feed is attached.
    // `on` is explicit configuration and reported as what runs: nothing forges it yet.
    boolean feedWired = body.feed() != null && body.feed().attached();
    String speculative =
        body.speculative() == null
            ? "off"
            : body.speculative().mode() == SpeculativeShadow.Mode.ON
                ? "shadow(on requested, speculative forge not wired)"
                : feedWired ? "shadow" : "shadow(no-feed)";
    String timers = ForgePhaseTimers.enabled() ? "on" : "off";
    String spin = spinToBoundary ? "on(" + spinPreBoundaryMs + "ms)" : "off";
    return "⚒️  forge fast paths: prebuild="
        + prebuild
        + " pendingWait="
        + pendingWait
        + " poisonBench="
        + poison
        + " phaseTimers="
        + timers
        + " spinToBoundary="
        + spin
        + " prebuildEb="
        + ebPrebuild
        + " prebuildRearm="
        + rearm
        + " txFacts="
        + ForgeTxFacts.describe(mempoolPresent)
        + " speculative="
        + speculative
        + " reconcileWait="
        + ForgeReconcileWait.describe(reconcileWaitMs)
        + " ebMaxTxs="
        + com.zw3rk.bean.node.forge.ForgeEbCap.describe(
            com.zw3rk.bean.node.forge.ForgeEbCap.configuredMaxTxs())
        + " ebMaxClosureBytes="
        + com.zw3rk.bean.node.forge.ForgeEbCap.describe(
            com.zw3rk.bean.node.forge.ForgeEbCap.configuredMaxClosureBytes())
        + " ebClosureBytesRange="
        + com.zw3rk.bean.node.forge.ForgeEbSizeRange.describeConfigured()
        // empty when ebTxCountRange/ebSelection are unset: the line is then unchanged
        + com.zw3rk.bean.node.forge.ForgeEbComposition.describeConfigured();
  }
}
