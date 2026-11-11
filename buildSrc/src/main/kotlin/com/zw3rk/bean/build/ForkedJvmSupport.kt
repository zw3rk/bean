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

package com.zw3rk.bean.build

import java.io.File
import org.gradle.process.JavaForkOptions

/**
 * Resolves libsodium's absolute path from the dev-shell library-path environment variables
 * (CRY-1): macOS strips DYLD_* variables from a forked JVM, so a bare library name fails to
 * dlopen there even though the nix shell sets DYLD_FALLBACK_LIBRARY_PATH. Returns null when no
 * `libsodium.{dylib,so}` is found on any of those paths.
 */
fun resolveLibsodiumPath(): String? {
    val libDirs =
        listOf("DYLD_FALLBACK_LIBRARY_PATH", "DYLD_LIBRARY_PATH", "LD_LIBRARY_PATH")
            .mapNotNull { System.getenv(it) }
            .flatMap { it.split(":") }
    return libDirs.asSequence()
        .flatMap { d -> sequenceOf("$d/libsodium.dylib", "$d/libsodium.so") }
        .firstOrNull { File(it).isFile }
}

/**
 * Forwards each named system property from the Gradle JVM to this forked JVM's `-D` set, when
 * present on the Gradle JVM. A `-D` on the gradle CLI sets the property on the daemon, not on a
 * forked Test/JavaExec child, so overrides the child needs to see must be re-applied explicitly.
 */
fun JavaForkOptions.forwardSystemProperties(vararg keys: String) {
    for (key in keys) {
        System.getProperty(key)?.let { systemProperty(key, it) }
    }
}
