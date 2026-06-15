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
package com.zw3rk.bean.network.protocols.handshake;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * CDDL conformance gate (G8 hardening): bean's own encoded wire messages must conform to the
 * vendored Cardano grammar ({@code cddl/specs/}), so an encoder change that drifts from the spec is
 * caught before it reaches the wire. Here: the N2N handshake {@code MsgProposeVersions} bean sends
 * as an initiator, validated against {@code handshake-node-to-node.cddl} with the {@code cddl} tool
 * (RFC 8610). Skipped when {@code cddl} is unavailable (use the flake's {@code cddl}, or {@code nix
 * run nixpkgs#cddl} as a fallback).
 */
final class HandshakeCddlConformanceTest {

  private static final long MAGIC = 764824073L; // a valid word32 (mainnet magic)

  @Test
  void beanHandshakeProposeConformsToTheNodeToNodeCddl() throws Exception {
    Path spec = locateRepoFile("cddl/specs/handshake-node-to-node.cddl");
    Assumptions.assumeTrue(spec != null, "vendored handshake CDDL not found");
    List<String> cddl = cddlCommand();
    Assumptions.assumeTrue(
        cddl != null, "cddl tool unavailable (add to flake or have nix on PATH)");

    // bean's initiator MsgProposeVersions for the live N2N versions (13/14).
    byte[] propose = Handshake.proposeVersions(MAGIC, 13, 14);
    Path data = Files.createTempFile("bean-handshake-propose", ".cbor");
    Files.write(data, propose);
    try {
      validate(cddl, spec, data);
    } finally {
      Files.deleteIfExists(data);
    }
  }

  /** Run {@code cddl <spec> validate <data.cbor>} and assert it conforms (exit 0). */
  private static void validate(List<String> cddl, Path spec, Path data) throws Exception {
    List<String> cmd = new ArrayList<>(cddl);
    cmd.add(spec.toString());
    cmd.add("validate");
    cmd.add(data.toString());
    Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
    String out = new String(p.getInputStream().readAllBytes());
    if (!p.waitFor(180, TimeUnit.SECONDS)) {
      p.destroyForcibly();
      fail("cddl validate timed out");
    }
    // A tool that cannot even load (e.g. the cddl gem's base64 LoadError on Ruby 3.4) is an
    // environment problem, not a bean nonconformance — skip rather than fail.
    Assumptions.assumeFalse(
        out.contains("LoadError") || out.contains("cannot load such file"),
        "cddl tool failed to load (environment); skipping conformance check:\n" + out);
    assertEquals(
        0,
        p.exitValue(),
        "bean's MsgProposeVersions must conform to handshake-node-to-node.cddl; cddl said:\n"
            + out);
  }

  /**
   * Prefer {@code cddl} on PATH (the flake dep); fall back to {@code nix shell} with the cddl gem +
   * base64 (which Ruby 3.4 dropped from default gems — the cddl gem requires it).
   */
  private static List<String> cddlCommand() {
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

  /**
   * Walk up from the test's working directory to find a repo-relative file (cwd is a module dir).
   */
  private static Path locateRepoFile(String relative) {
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
