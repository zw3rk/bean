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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * L-CERT gap 3 — <b>a production {@code EbFoldingBlockSink} must declare its certificate posture
 * explicitly</b>.
 *
 * <p>The original defect was not that accept-all is always wrong; it is that accept-all was
 * <em>inherited silently</em>. {@code FromGenesisCertStateReplay} constructed a sink, never called
 * {@code setCertVerifier}, and so rebuilt ledger state from genesis without ever checking a
 * certificate — with no compiler error, no failing test and no log line. The omission was
 * invisible precisely because it looked like nothing.
 *
 * <p><b>Why a build-time check and not an unverifiable default.</b> Flipping the field default to
 * {@code NOT_WIRED} was tried and rejected on evidence: it broke 48 tests across ten files that
 * compose this sink to exercise closure fetch, stalls, the repair queue and Gate B, none of which
 * concern certificates. Their failures read as "the closure folded 0 times", pointing at the
 * closure machinery rather than at missing wiring — so the runtime default punishes the wrong
 * population with the wrong message. This check punishes the right one: whoever adds a production
 * construction site, at build time, naming the file and line.
 *
 * <p>The check deliberately does <b>not</b> require any particular posture. Accept-all is correct
 * for the from-genesis replay, whose input is bean's own already-accepted chain rather than the
 * network. What it requires is that the choice be written down where a reviewer sees it.
 */
final class Regression_lcert_every_production_sink_declares_a_cert_posture {

  /** Production sources only. Tests compose this sink freely and are not the hazard. */
  private static final List<Path> ROOTS =
      List.of(Path.of("src/main/java"), Path.of("../node-app/src/main/java"));

  private record Site(Path file, int line) {
    @Override
    public String toString() {
      return file.getFileName() + ":" + line;
    }
  }

  private static Path mainRoot() {
    for (Path p : ROOTS) {
      if (Files.isDirectory(p)) {
        return p;
      }
    }
    throw new IllegalStateException("cannot locate node-app/src/main/java from " + Path.of("").toAbsolutePath());
  }

  private static List<Path> javaFiles(Path root) throws IOException {
    try (Stream<Path> walk = Files.walk(root)) {
      return walk.filter(p -> p.toString().endsWith(".java")).sorted().toList();
    }
  }


  /**
   * Strip {@code //} and block comments. Not a Java parser — it does not need to be. It must only
   * stop prose from satisfying the predicate, and it errs toward removing too much, which can only
   * make the check stricter.
   */
  static String stripComments(String src) {
    StringBuilder out = new StringBuilder(src.length());
    boolean inBlock = false;
    for (String line : src.split("\n", -1)) {
      StringBuilder kept = new StringBuilder();
      int i = 0;
      while (i < line.length()) {
        if (inBlock) {
          int end = line.indexOf("*/", i);
          if (end < 0) {
            i = line.length();
          } else {
            inBlock = false;
            i = end + 2;
          }
        } else if (line.startsWith("//", i)) {
          break;
        } else if (line.startsWith("/*", i)) {
          inBlock = true;
          i += 2;
        } else {
          kept.append(line.charAt(i));
          i++;
        }
      }
      out.append(kept).append('\n');
    }
    return out.toString();
  }

  @Test
  @DisplayName("every production EbFoldingBlockSink construction declares a certificate posture")
  void everyProductionConstructionDeclaresAPosture() throws IOException {
    Path root = mainRoot();
    List<Site> unwired = new ArrayList<>();
    int sites = 0;

    for (Path f : javaFiles(root)) {
      // The sink's own file defines the type; it does not construct one for production use.
      if (f.getFileName().toString().equals("EbFoldingBlockSink.java")) {
        continue;
      }
      List<String> lines = Files.readAllLines(f, StandardCharsets.UTF_8);
      String whole = String.join("\n", lines);
      if (!whole.contains("new EbFoldingBlockSink(")) {
        continue;
      }
      // CODE ONLY. Proving this check red caught it matching its own explanatory comment — a file
      // that merely SAYS "setCertVerifier" would have satisfied it, which is precisely the
      // vacuous-check failure this finding is about. Strip comments before deciding.
      String code = stripComments(whole);
      // A posture is declared either by passing a CertVerifier to the constructor or by calling
      // setCertVerifier somewhere in the same file. Deliberately file-scoped rather than
      // flow-sensitive: the point is reviewability, and a reader of this file must be able to see
      // the decision without tracing control flow.
      boolean declares = code.contains("setCertVerifier(") || code.contains("CertVerifier.");
      for (int i = 0; i < lines.size(); i++) {
        if (lines.get(i).contains("new EbFoldingBlockSink(")) {
          sites++;
          if (!declares) {
            unwired.add(new Site(f, i + 1));
          }
        }
      }
    }

    assertTrue(sites > 0, "the scan found no construction sites at all — the check has gone blind");
    assertTrue(
        unwired.isEmpty(),
        () ->
            "these production EbFoldingBlockSink sites do not declare a certificate posture, so they"
                + " silently inherit accept-all and apply certified EB transactions to the live UTxO"
                + " without checking the certificate (L-CERT): "
                + unwired
                + ". Call setCertVerifier(...) — or pass a CertVerifier — and say in a comment why"
                + " that posture is right for this path.");
  }

  @Test
  @DisplayName("the check would actually catch an unwired site (it is not vacuously green)")
  void theCheckIsNotVacuous() {
    // Guards the guard. A scan whose predicate is always true passes forever and protects nothing,
    // which is the failure mode this whole finding is about. Exercise the predicate on both shapes.
    String unwired = "  EbFoldingBlockSink s = new EbFoldingBlockSink(tracker, closures);";
    String wired =
        "  EbFoldingBlockSink s = new EbFoldingBlockSink(tracker, closures);\n"
            + "  s.setCertVerifier(EbFoldingBlockSink.CertVerifier.ACCEPT_ALL);";

    assertTrue(unwired.contains("new EbFoldingBlockSink("), "fixture shape is right");
    assertFalse(
        unwired.contains("setCertVerifier(") || unwired.contains("CertVerifier."),
        "an unwired site must NOT satisfy the predicate");
    assertTrue(
        wired.contains("setCertVerifier(") || wired.contains("CertVerifier."),
        "a wired site must satisfy the predicate");
  }
}
