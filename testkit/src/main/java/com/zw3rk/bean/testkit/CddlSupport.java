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
package com.zw3rk.bean.testkit;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Shared support for the CDDL conformance gate (G8 hardening): bean's own encoded wire messages are
 * validated against the vendored Cardano grammar in {@code cddl/specs/} using the RFC-8610 {@code
 * cddl} tool, so an encoder change that drifts from the spec is caught before it reaches the wire.
 *
 * <p>This consolidates the cross-module plumbing — locating the {@code cddl} tool (the flake dep,
 * or a {@code nix shell} fallback), locating a vendored spec relative to the repo root, and running
 * {@code cddl <spec> validate <data.cbor>} — so each protocol's conformance test only has to encode
 * a message and call {@link #validate}.
 *
 * <p>The {@code cddl} tool validates a CBOR document against the <em>first</em> rule in the spec
 * file. Every vendored spec puts the message-union rule first, so validating any single encoded
 * message against the whole file checks it against the union of legal messages.
 */
public final class CddlSupport {

  private CddlSupport() {}

  /**
   * Marker thrown when the environment has no usable {@code cddl}; callers should skip, not fail.
   */
  public static final class CddlUnavailable extends RuntimeException {
    CddlUnavailable(String message) {
      super(message);
    }
  }

  /** Outcome of a {@code cddl validate} run: the exit code plus the tool's combined output. */
  public record Result(int exitCode, String output) {
    public boolean conforms() {
      return exitCode == 0;
    }

    /**
     * A tool that cannot even load (e.g. the cddl gem's {@code base64} LoadError on Ruby 3.4) is an
     * environment problem, not a bean nonconformance — callers should skip in that case.
     */
    public boolean toolFailedToLoad() {
      return output.contains("LoadError") || output.contains("cannot load such file");
    }
  }

  /**
   * Validate {@code cbor} against the vendored spec at {@code cddl/specs/<specRelativeName>}. The
   * bytes are written to a temp file and fed to {@code cddl <spec> validate <file>}.
   *
   * @throws CddlUnavailable when no {@code cddl} tool or the spec file can be found — the caller is
   *     expected to translate this into a JUnit assumption (skip), not a failure.
   */
  public static Result validate(String specRelativeName, byte[] cbor) throws Exception {
    Path spec = locateRepoFile("cddl/specs/" + specRelativeName);
    if (spec == null) {
      throw new CddlUnavailable("vendored CDDL spec not found: " + specRelativeName);
    }
    List<String> cddl = cddlCommand();
    if (cddl == null) {
      throw new CddlUnavailable("cddl tool unavailable (add to flake or have nix on PATH)");
    }
    Path data = Files.createTempFile("bean-cddl", ".cbor");
    Files.write(data, cbor);
    try {
      List<String> cmd = new ArrayList<>(cddl);
      cmd.add(spec.toString());
      cmd.add("validate");
      cmd.add(data.toString());
      return runBounded(cmd, 180, TimeUnit.SECONDS);
    } finally {
      Files.deleteIfExists(data);
    }
  }

  /**
   * Run {@code cmd} and collect its merged output, bounded by {@code timeout}. The output is drained
   * on its own thread: reading it on the caller before {@code waitFor} would block forever on a
   * hung tool, which is exactly the case the timeout exists for (ZD233).
   */
  static Result runBounded(List<String> cmd, long timeout, TimeUnit unit) throws Exception {
    Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
    java.util.concurrent.CompletableFuture<String> out =
        java.util.concurrent.CompletableFuture.supplyAsync(
            () -> {
              try {
                return new String(p.getInputStream().readAllBytes());
              } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
              }
            });
    if (!p.waitFor(timeout, unit)) {
      p.descendants().forEach(ProcessHandle::destroyForcibly);
      p.destroyForcibly();
      out.cancel(true);
      throw new IOException("cddl validate timed out");
    }
    return new Result(p.exitValue(), out.get(30, TimeUnit.SECONDS));
  }

  /**
   * Prefer {@code cddl} on PATH (the flake dep); fall back to {@code nix shell} with the cddl gem +
   * base64 (which Ruby 3.4 dropped from default gems — the cddl gem requires it). {@code null} when
   * neither is available.
   */
  public static List<String> cddlCommand() {
    if (onPath("cddl")) {
      return List.of("cddl");
    }
    if (onPath("nix")) {
      return List.of("nix", "shell", "nixpkgs#cddl", "nixpkgs#rubyPackages.base64", "-c", "cddl");
    }
    return null;
  }

  private static boolean onPath(String exe) {
    String path = System.getenv("PATH");
    if (path == null) {
      return false;
    }
    for (String dir : path.split(File.pathSeparator)) {
      if (new File(dir, exe).canExecute()) {
        return true;
      }
    }
    return false;
  }

  /** Walk up from the test's working directory (a module dir) to find a repo-relative file. */
  public static Path locateRepoFile(String relative) {
    File dir = new File("").getAbsoluteFile();
    for (int i = 0; i < 6 && dir != null; i++, dir = dir.getParentFile()) {
      File candidate = new File(dir, relative);
      if (candidate.isFile()) {
        return candidate.toPath();
      }
    }
    return null;
  }
}
