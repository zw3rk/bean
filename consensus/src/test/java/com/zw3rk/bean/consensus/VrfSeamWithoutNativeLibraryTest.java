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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * T9/F5b: a VRF-dependent consensus path runs on a <b>fake VRF backend with no native library
 * present</b>. This is the whole point of the {@code Vrf} seam, and the defect it closes: before
 * it, {@link BlockForge}, {@link HeaderValidator} and {@link LeadershipScheduleProbe} named {@code
 * SodiumVrf} directly, so none of them could be exercised at all without libsodium on the loader
 * path — the consensus leadership predicate had no test that did not also test libsodium.
 *
 * <p><b>Why a classloader and not just {@code Vrf.setBackend(fake)}.</b> Two reasons, both
 * necessary. First, {@code Vrf}'s backend is process-wide and <em>latched</em> after first use
 * (deliberately — see {@code Vrf.setBackend}), so in a shared test JVM any earlier test that
 * touched the VRF would make the install throw; a fresh classloader gives this test a fresh static.
 * Second, and more important: installing a fake while {@code crypto-ffi-sodium} sits on the
 * classpath proves nothing about needing it. Loading the consensus path in a loader that <em>does
 * not contain the native module at all</em> does — and the payload asserts exactly that, by
 * requiring {@code Class.forName} on the sodium types to fail there.
 *
 * <p>The work happens in {@link VrfSeamPayload}, loaded by that isolating loader and invoked
 * through {@link Runnable} (a JDK type, hence shared across the boundary). Its failures arrive here
 * as plain {@link AssertionError}s.
 */
final class VrfSeamWithoutNativeLibraryTest {

  private static final String NATIVE_MODULE = "crypto-ffi-sodium";
  private static final String SODIUM_VRF = "com.zw3rk.bean.crypto.sodium.SodiumVrf";

  @Test
  void consensusVrfPathRunsOnAFakeBackendWithTheNativeModuleAbsent() throws Exception {
    // Precondition, asserted rather than assumed: the native module IS on this JVM's test
    // classpath. Without this the exclusion below could be excluding nothing, and the test would
    // pass for the wrong reason. initialize=false so merely checking does not dlopen libsodium.
    assertDoesNotThrow(
        () -> Class.forName(SODIUM_VRF, false, getClass().getClassLoader()),
        "precondition: "
            + SODIUM_VRF
            + " must be on the test classpath for the exclusion to mean"
            + " anything");

    List<URL> classpath = classpathWithout(NATIVE_MODULE);
    assertTrue(
        classpath.size() < rawClasspath().size(),
        "precondition: at least one classpath entry should have been dropped for " + NATIVE_MODULE);

    // Parent is the PLATFORM loader, not the app loader: every application class — Vrf, BlockForge,
    // LeadershipScheduleProbe, the payload — is reloaded from the filtered classpath rather than
    // delegated to the loader that can still see the native module.
    try (URLClassLoader isolated =
        new URLClassLoader(
            "no-native-crypto",
            classpath.toArray(URL[]::new),
            ClassLoader.getPlatformClassLoader())) {
      Object payload =
          isolated.loadClass(VrfSeamPayload.class.getName()).getDeclaredConstructor().newInstance();
      assertNotNull(payload);
      assertTrue(
          payload.getClass().getClassLoader() == isolated,
          "the payload must run in the isolating loader, not this one");
      ((Runnable) payload).run(); // AssertionError propagates as the test failure
    }
  }

  private static List<String> rawClasspath() {
    return List.of(System.getProperty("java.class.path").split(File.pathSeparator));
  }

  private static List<URL> classpathWithout(String moduleDirectoryName)
      throws MalformedURLException {
    List<URL> urls = new ArrayList<>();
    for (String entry : rawClasspath()) {
      if (entry.isEmpty() || entry.contains(moduleDirectoryName)) {
        continue;
      }
      urls.add(Path.of(entry).toUri().toURL());
    }
    return urls;
  }
}
