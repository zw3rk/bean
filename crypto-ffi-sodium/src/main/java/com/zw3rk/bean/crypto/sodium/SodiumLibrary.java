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

import java.io.File;
import java.lang.foreign.Arena;
import java.lang.foreign.SymbolLookup;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Resolves and loads the libsodium native library for the FFM bindings ({@link SodiumEd25519},
 * {@link SodiumVrf}) — the shared loader for CRY-1 — and resolves libblst's path for {@link
 * Bls12381} the same way (HC76).
 *
 * <p><b>Why not just {@code mapLibraryName("sodium")}?</b> A bare leaf name relies on the dynamic
 * loader's search path. On macOS the loader ignores {@code DYLD_FALLBACK_LIBRARY_PATH} for a JVM
 * forked by a hardened-runtime parent (e.g. a Gradle {@code JavaExec}/test worker), so the bare
 * name fails to {@code dlopen} even though the nix dev shell exports the path — and CRY-1 then
 * refuses to boot. An <em>absolute</em> path always loads. We resolve it ourselves, in order:
 *
 * <ol>
 *   <li>the {@code cardano.bean.libsodium.path} system property, if set (explicit override);
 *   <li>else the first {@code libsodium.dylib}/{@code libsodium.so} found by scanning {@code
 *       DYLD_FALLBACK_LIBRARY_PATH} / {@code DYLD_LIBRARY_PATH} / {@code LD_LIBRARY_PATH} — these
 *       <em>environment</em> variables are inherited by the fork (it is the loader, not the env,
 *       that drops {@code DYLD_*});
 *   <li>else the platform leaf name (Linux, where {@code LD_LIBRARY_PATH} drives the loader, and
 *       any host where libsodium is on the default search path).
 * </ol>
 */
final class SodiumLibrary {

  private SodiumLibrary() {}

  /** Open libsodium via {@link #resolvePath()} into a process-global lookup. */
  static SymbolLookup load() {
    return SymbolLookup.libraryLookup(resolvePath(), Arena.global());
  }

  /** The libsodium path to load (absolute when resolvable; the platform leaf name otherwise). */
  static String resolvePath() {
    return resolvePath("cardano.bean.libsodium.path", "sodium", System::getenv);
  }

  /**
   * The path to load native library {@code baseName} from, by the resolution in the class doc: the
   * {@code property} system property, else the first {@code mapLibraryName(baseName)} file on the
   * library-path environment variables ({@code env}), else the platform leaf name. HC76: libblst
   * ({@link Bls12381}) resolves through here too; it used to load by the bare leaf name and so
   * failed to {@code dlopen} in a forked hardened-runtime JVM where libsodium loaded.
   */
  static String resolvePath(
      String property, String baseName, java.util.function.UnaryOperator<String> env) {
    String prop = System.getProperty(property);
    if (prop != null && !prop.isBlank()) {
      return prop;
    }
    String leaf = System.mapLibraryName(baseName); // lib<base>.dylib / lib<base>.so
    for (String var :
        new String[] {"DYLD_FALLBACK_LIBRARY_PATH", "DYLD_LIBRARY_PATH", "LD_LIBRARY_PATH"}) {
      String value = env.apply(var);
      if (value == null || value.isEmpty()) {
        continue;
      }
      for (String dir : value.split(File.pathSeparator)) {
        if (dir.isEmpty()) {
          continue;
        }
        Path candidate = Path.of(dir, leaf);
        if (Files.isRegularFile(candidate)) {
          return candidate.toString();
        }
      }
    }
    return leaf;
  }
}
