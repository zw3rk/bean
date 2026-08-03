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

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import org.junit.jupiter.api.Test;

/**
 * The producer entry point every deployment launcher targets must stay launchable, and must stay at
 * the name the build advertises.
 *
 * <p>Launchers do not run {@code Main}; they run {@link FullNodeMain} directly off {@code -cp
 * lib/*}. That fully-qualified name therefore travels as a STRING through shell scripts and Nix
 * expressions, where nothing type-checks it against the bytes it is supposed to launch. On
 * 2026-08-03 that gap produced an outage: the {@code io.iohk} to {@code io.iog} rename rewrote the
 * string in the darwin-2 launchers while the deployed bundles still shipped the old namespace.
 * Nothing had restarted since the rename, so the mismatch was invisible until a restart turned a
 * wedged preprod into a down preprod — {@code ClassNotFoundException} on every supervisor relaunch.
 *
 * <p>The build now publishes the name as the {@code Bean-Producer-Main-Class} manifest attribute so
 * a launcher can read it out of the jar instead of hardcoding it. This test is the other half: it
 * pins that the advertised name resolves to a class that is actually launchable, so a future package
 * move cannot leave the manifest — and therefore every launcher that trusts it — pointing at nothing.
 */
final class ProducerEntryPointTest {

  /** Must match {@code producerMainClass} in node-app/build.gradle.kts. */
  private static final String ADVERTISED = "com.zw3rk.bean.node.FullNodeMain";

  @Test
  void theAdvertisedProducerEntryPointResolves() throws Exception {
    Class<?> entry = Class.forName(ADVERTISED);
    assertEquals(
        FullNodeMain.class,
        entry,
        "the manifest attribute must name THE producer class, not a same-named stand-in");
  }

  @Test
  void theProducerEntryPointIsLaunchable() throws Exception {
    Method main = FullNodeMain.class.getMethod("main", String[].class);
    assertTrue(Modifier.isPublic(main.getModifiers()), "main must be public");
    assertTrue(Modifier.isStatic(main.getModifiers()), "main must be static");
    assertEquals(void.class, main.getReturnType(), "main must return void");
  }

  @Test
  void theAdvertisedNameIsInTheOwnersNamespace() {
    // The rename is complete in source; a launcher string is the one place it could silently regress.
    assertTrue(
        ADVERTISED.startsWith("com.zw3rk.bean."),
        "the producer entry point must live in the zw3rk namespace, not a legacy one: " + ADVERTISED);
  }
}
