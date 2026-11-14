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
package com.zw3rk.bean.crypto.sodium;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * HC76: {@link Bls12381} loaded libblst by its bare leaf name, which a JVM forked by a macOS
 * hardened-runtime parent cannot {@code dlopen} ({@code DYLD_*} is dropped by the loader, not by
 * the environment). {@link SodiumLibrary} already solved that for libsodium by scanning the
 * library-path environment variables for an absolute path; libblst now resolves through it.
 */
final class Regression_hc76_blst_resolves_like_sodium {

  @Test
  void blstResolvesToAnAbsolutePathFromTheFallbackLibraryPath(@TempDir Path dir) throws Exception {
    Path empty = Files.createDirectories(dir.resolve("empty"));
    Path libs = Files.createDirectories(dir.resolve("libs"));
    Path blst = Files.createFile(libs.resolve(System.mapLibraryName("blst")));
    Map<String, String> env =
        Map.of("DYLD_FALLBACK_LIBRARY_PATH", empty + File.pathSeparator + libs);
    assertEquals(
        blst.toString(),
        SodiumLibrary.resolvePath("hc76.test.unset.property", "blst", env::get),
        "the first directory holding libblst wins, as an absolute path");
  }

  @Test
  void withNothingOnThePathsTheLeafNameStands() {
    assertEquals(
        System.mapLibraryName("blst"),
        SodiumLibrary.resolvePath("hc76.test.unset.property", "blst", var -> null));
  }

  @Test
  void theSystemPropertyStillOverrides(@TempDir Path dir) {
    String key = "hc76.test.libblst.path";
    System.setProperty(key, "/explicit/libblst.dylib");
    try {
      assertEquals(
          "/explicit/libblst.dylib", SodiumLibrary.resolvePath(key, "blst", var -> dir.toString()));
    } finally {
      System.clearProperty(key);
    }
  }
}
