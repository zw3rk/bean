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

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

/**
 * The build's git short hash, the same identity the deploy bundle carries ({@code
 * cardano-bean-<git-short-hash>}). The producer stamps it into {@code forge-restarts-<network>.csv}
 * on startup (#61) so the forge PDF annotates restart/version events automatically, instead of the
 * deploy script appending the row by hand.
 *
 * <p>The value is baked in at build time: the {@code generateBuildInfo} Gradle task writes {@code
 * git rev-parse --short HEAD} into a {@code build-info.properties} classpath resource. When git (or
 * a {@code .git} dir) is unavailable at build time — e.g. building from a source tarball — the task
 * falls back to {@value #UNKNOWN}, so this class never throws and always returns a usable string.
 *
 * <p>Read once at class-load into a {@code static final} (no per-call I/O); not mutable state.
 */
public final class BuildVersion {

  private BuildVersion() {}

  /** Stable sentinel when no git hash could be embedded at build time. */
  public static final String UNKNOWN = "unknown";

  /** Classpath location of the generated resource (see node-app's {@code generateBuildInfo}). */
  private static final String RESOURCE = "/build-info.properties";

  /** Resolved once at class load; immutable thereafter. */
  private static final String GIT_SHORT = load("git.short");

  /** The deploy bundle sha, resolved once at class load; immutable thereafter. */
  private static final String BUNDLE_SHA = load("bundle.sha");

  /** The build's git short hash, or {@value #UNKNOWN} if it could not be embedded. Never null. */
  public static String gitShort() {
    return GIT_SHORT;
  }

  /**
   * The deploy bundle sha for the WP1 run-provenance row: the {@code BEAN_BUNDLE_SHA} env the
   * deploy may set (authoritative), else a {@code bundle.sha} embedded at build time, else {@value
   * #UNKNOWN}. The bundle is named {@code cardano-bean-<git-short-hash>}, so {@link #gitShort()}
   * carries the actual build identity when the bundle sha is not separately stamped. Never null.
   */
  public static String bundleSha() {
    String env = System.getenv("BEAN_BUNDLE_SHA");
    if (env != null && !env.isBlank()) {
      return env.trim();
    }
    return BUNDLE_SHA;
  }

  // Read the embedded resource defensively: any absence/garbage degrades to UNKNOWN rather than
  // breaking a node that merely wants to log its version.
  private static String load(String key) {
    try (InputStream in = BuildVersion.class.getResourceAsStream(RESOURCE)) {
      if (in == null) {
        return UNKNOWN;
      }
      Properties p = new Properties();
      p.load(in);
      String v = p.getProperty(key, "").trim();
      return v.isEmpty() ? UNKNOWN : v;
    } catch (IOException e) {
      return UNKNOWN;
    }
  }
}
