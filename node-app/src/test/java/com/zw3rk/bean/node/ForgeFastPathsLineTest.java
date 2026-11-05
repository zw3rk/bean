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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.node.forge.ForgeBodyPrebuild;
import com.zw3rk.bean.node.forge.ForgePhaseTimers;
import com.zw3rk.bean.node.forge.ForgeTxFacts;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The producer's boot summary of its forge fast paths: the on and the off spellings. */
final class ForgeFastPathsLineTest {

  @AfterEach
  void reset() {
    ForgePhaseTimers.resetForTest();
  }

  /** A minimal body supplier: an empty mempool (or none) and the given pre-build lead. */
  private static ProducerWiring.ForgeBody body(long prebuildMs, boolean withMempool) {
    return body(prebuildMs, withMempool, null);
  }

  private static ProducerWiring.ForgeBody body(
      long prebuildMs, boolean withMempool, ForgeBodyPrebuild.EbPrebuilder ebPrebuilder) {
    return ProducerWiring.productionForgeBody(
        withMempool ? new Mempool(new HashMap<>(), new ProtocolParams(0, 0), -1, 1 << 20) : null,
        new AtomicBoolean(),
        () -> new BlockPacker.Limits(1, 0, 0),
        () -> 10,
        null,
        null,
        new AtomicReference<>(List.of()),
        new AtomicReference<>(ForgeTelemetrySink.DIRECT),
        null,
        null,
        null,
        () -> "tip",
        () -> "token",
        prebuildMs,
        new ForgeBodyPrebuild.Stats(),
        ebPrebuilder);
  }

  @Test
  void allOn() {
    ForgePhaseTimers.configureForTest(true, null, null);
    assertEquals(
        "⚒️  forge fast paths: prebuild=on(400ms, schedule=yes) pendingWait=on(400ms)"
            + " poisonBench=on phaseTimers=on spinToBoundary=on(25ms)"
            + " prebuildEb=off(prebuildEb=false) prebuildRearm=off(prebuildRearm=false)"
            + " txFacts=on(default)"
            + " speculative=off reconcileWait=off ebMaxTxs=off ebMaxClosureBytes=off ebClosureBytesRange=off",
        ForgeFastPaths.line(body(400L, true), 400L, true, true, 400L, true, true, true, 25L, 0L));
  }

  @Test
  void prebuildOffByConfiguration() {
    ForgePhaseTimers.configureForTest(false, null, null);
    assertEquals(
        "⚒️  forge fast paths: prebuild=off(prebuildMs=0) pendingWait=off(waitForPendingMs=0)"
            + " poisonBench=off(no bench) phaseTimers=off spinToBoundary=off"
            + " prebuildEb=off(no prebuild) prebuildRearm=off(no prebuild)"
            + " txFacts=on(default)"
            + " speculative=off reconcileWait=off ebMaxTxs=off ebMaxClosureBytes=off ebClosureBytesRange=off",
        ForgeFastPaths.line(body(0L, true), 0L, true, true, 0L, false, false, false, 0L, 0L));
  }

  @Test
  void prebuildOffWithoutAMempool() {
    ForgePhaseTimers.configureForTest(true, null, null);
    assertEquals(
        "⚒️  forge fast paths: prebuild=off(no mempool) pendingWait=on(250ms)"
            + " poisonBench=off(monitor only) phaseTimers=on spinToBoundary=off"
            + " prebuildEb=off(no prebuild) prebuildRearm=off(no prebuild)"
            + " txFacts=off(no mempool)"
            + " speculative=off reconcileWait=off ebMaxTxs=off ebMaxClosureBytes=off ebClosureBytesRange=off",
        ForgeFastPaths.line(body(400L, false), 400L, false, true, 250L, true, false, false, 25L, 0L));
  }

  @Test
  void prebuildEbIsOnWhenTheWiringBuiltAnEbPrebuilder() {
    ForgePhaseTimers.configureForTest(false, null, null);
    ForgeBodyPrebuild.EbPrebuilder eb =
        new ForgeBodyPrebuild.EbPrebuilder() {
          @Override
          public Object prepare(long slot, List<com.zw3rk.bean.ledger.conway.Mempool.Tx> o) {
            return null;
          }

          @Override
          public void deliver(Object prepared) {}
        };
    assertEquals(
        "⚒️  forge fast paths: prebuild=on(400ms, schedule=yes) pendingWait=on(400ms)"
            + " poisonBench=on phaseTimers=off spinToBoundary=on(25ms) prebuildEb=on"
            + " prebuildRearm=off(prebuildRearm=false)"
            + ""
            + " txFacts=on(default)"
            + " speculative=off reconcileWait=off ebMaxTxs=off ebMaxClosureBytes=off ebClosureBytesRange=off",
        ForgeFastPaths.line(body(400L, true, eb), 400L, true, true, 400L, true, true, true, 25L, 0L));
  }

  @Test
  void prebuildRearmIsOnWhenFlaggedAndOnAPrebuildWithAMempool() {
    ForgePhaseTimers.configureForTest(false, null, null);
    String key = ForgeBodyPrebuild.REARM_PROPERTY;
    System.setProperty(key, "true");
    try {
      assertTrue(
          ForgeFastPaths.line(body(400L, true), 400L, true, true, 400L, true, true, true, 25L, 0L)
              .contains(" prebuildRearm=on "));
      // Flag set but nothing to re-arm: the pre-build itself is off.
      assertTrue(
          ForgeFastPaths.line(body(0L, true), 0L, true, true, 400L, true, true, true, 25L, 0L)
              .contains(" prebuildRearm=off(no prebuild) "));
    } finally {
      System.clearProperty(key);
    }
  }

  @Test
  void speculativeIsOffByDefaultAndShadowOnlyWhenConfigured() {
    ForgePhaseTimers.configureForTest(false, null, null);
    String key = SpeculativeShadow.PROPERTY;
    String saved = System.getProperty(key);
    try {
      System.clearProperty(key);
      assertTrue(
          ForgeFastPaths.line(body(400L, true), 400L, true, true, 400L, true, true, true, 25L, 0L)
              .contains(" speculative=off "));
      System.setProperty(key, "shadow");
      assertTrue(
          ForgeFastPaths.line(body(400L, true), 400L, true, true, 400L, true, true, true, 25L, 0L)
              .contains(" speculative=shadow "));
      // `on` is explicit configuration, and it is reported as what runs: nothing forges it yet.
      System.setProperty(key, "on");
      assertTrue(
          ForgeFastPaths.line(body(400L, true), 400L, true, true, 400L, true, true, true, 25L, 0L)
              .contains(" speculative=shadow(on requested, speculative forge not wired) "));
      // A mempool-less producer has nothing to speculate on.
      System.setProperty(key, "shadow");
      assertTrue(
          ForgeFastPaths.line(body(400L, false), 400L, false, true, 400L, true, true, true, 25L, 0L)
              .contains(" speculative=off "));
    } finally {
      if (saved == null) {
        System.clearProperty(key);
      } else {
        System.setProperty(key, saved);
      }
    }
  }

  @Test
  void prebuildEbNamesWhyItIsOff() {
    ForgePhaseTimers.configureForTest(false, null, null);
    String key = ForgeBodyPrebuild.EB_PROPERTY;
    System.setProperty(key, "true");
    try {
      // Flag set but the wiring built no builder (no Leios producer): say so.
      assertTrue(
          ForgeFastPaths.line(body(400L, true), 400L, true, true, 400L, true, true, true, 25L, 0L)
              .contains(" prebuildEb=off(no leios) "));
    } finally {
      System.clearProperty(key);
    }
  }

  @Test
  void txFactsNamesItsStateFromTheFlagAndTheMempool() {
    ForgePhaseTimers.configureForTest(false, null, null);
    String key = ForgeTxFacts.PROPERTY;
    System.setProperty(key, "true");
    try {
      assertTrue(
          ForgeFastPaths.line(body(400L, true), 400L, true, true, 400L, true, true, true, 25L, 0L)
              .contains(" txFacts=on(explicit) "));
      assertTrue(
          ForgeFastPaths.line(body(400L, false), 400L, false, true, 400L, true, true, true, 25L, 0L)
              .contains(" txFacts=off(no mempool) "));
      System.setProperty(key, "false");
      assertTrue(
          ForgeFastPaths.line(body(400L, true), 400L, true, true, 400L, true, true, true, 25L, 0L)
              .contains(" txFacts=off(txFacts=false) "));
    } finally {
      System.clearProperty(key);
    }
  }

  @Test
  void reconcileWaitNamesItsBound() {
    ForgePhaseTimers.configureForTest(false, null, null);
    assertTrue(
        ForgeFastPaths.line(body(400L, true), 400L, true, true, 400L, true, true, true, 25L, 600L)
            .contains(" reconcileWait=on(600ms) ebMaxTxs=off"));
    assertTrue(
        ForgeFastPaths.line(body(400L, true), 400L, true, true, 400L, true, true, true, 25L, 0L)
            .endsWith(" reconcileWait=off ebMaxTxs=off ebMaxClosureBytes=off ebClosureBytesRange=off"));
  }
}
