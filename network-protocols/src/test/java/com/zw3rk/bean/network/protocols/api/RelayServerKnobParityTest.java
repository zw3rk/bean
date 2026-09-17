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
package com.zw3rk.bean.network.protocols.api;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.network.protocols.relay.RelayServer;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Keeps {@link InboundN2nListener.Settings} honest about {@link RelayServer}'s evolving tunables
 * (AR4 F11, scope-corrected).
 *
 * <p>The facade is not a parallel implementation — it <em>constructs</em> a {@code RelayServer}.
 * Production inbound traffic, however, does not go through the facade: it goes through {@code
 * RelayServer} directly. So the two can drift in one specific, silent way: someone tunes a {@code
 * RelayServer} knob on the production path, and a facade-hosted listener keeps the default because
 * {@code Settings} has no way to say otherwise. Nothing caught that, which is the real gap behind
 * F11 — the report's "no in-repo caller at all" framing was refuted (two dedicated test classes
 * exercise the facade), so a general behaviour-parity test would largely duplicate what exists.
 *
 * <p>The invariant asserted here is narrower and is the one that can actually break:
 * <strong>production must not tune a knob the facade cannot express.</strong> Today it holds
 * because no main-source caller tunes any of the three timeout knobs — only tests do, and a test
 * reaching past the facade is fine. The moment someone adds, say, {@code
 * relay.steadyStateReadTimeoutMillis(...)} to the production wiring without a matching {@code
 * Settings} component, this fails and names the knob.
 *
 * <p>Deliberately NOT asserted: that every knob appears in {@code Settings}. Mirroring an untuned
 * knob into a published record would be API churn for nothing, and {@code Settings} already carries
 * four back-compat constructors. The gate is the trigger, not the mirror.
 */
final class RelayServerKnobParityTest {

  /** Knob names {@code Settings} expresses under a different name. */
  private static final Map<String, String> ALIASES =
      Map.of("setEffectiveMaxConnections", "maxConnections");

  @Test
  @DisplayName("no production caller tunes a RelayServer knob the facade cannot express")
  void productionTunesOnlyFacadeExpressibleKnobs() {
    Set<String> knobs = relayServerKnobs();
    assertTrue(
        knobs.size() >= 4,
        "expected to discover RelayServer's knob setters by reflection, found: " + knobs);

    Set<String> expressible = settingsComponentNames();
    Path root = repoRoot();

    // Every main-source file that could wire a RelayServer on the production path.
    List<Path> sources = new ArrayList<>();
    sources.addAll(mainSources(root, "network-protocols"));
    sources.addAll(mainSources(root, "node-app"));
    sources.addAll(mainSources(root, "node-diffusion"));

    Map<String, List<String>> violations = new LinkedHashMap<>();
    for (String knob : knobs) {
      String facadeName = ALIASES.getOrDefault(knob, knob);
      if (expressible.contains(facadeName)) {
        continue; // the facade can express it; tuning it in production is fine
      }
      // A call of the form `<receiver>.<knob>(` — the fluent setters are invoked that way.
      Pattern call = Pattern.compile("\\.\\s*" + Pattern.quote(knob) + "\\s*\\(");
      for (Path f : sources) {
        // RelayServer declares the knobs; it is allowed to assign its own fields.
        if (f.getFileName().toString().equals("RelayServer.java")) {
          continue;
        }
        if (call.matcher(read(f)).find()) {
          violations.computeIfAbsent(knob, k -> new ArrayList<>()).add(root.relativize(f).toString());
        }
      }
    }

    if (!violations.isEmpty()) {
      StringBuilder sb =
          new StringBuilder(
              "production wiring tunes RelayServer knob(s) that InboundN2nListener.Settings cannot"
                  + " express, so a facade-hosted listener would silently keep the default:\n");
      violations.forEach(
          (knob, files) ->
              sb.append("  - ").append(knob).append(" tuned in ").append(files).append('\n'));
      sb.append(
          "Fix by adding a matching Settings component (and wiring it at the RelayServer"
              + " construction in InboundN2nListener), or by registering an alias in ALIASES if"
              + " Settings already expresses it under another name.");
      fail(sb.toString());
    }
  }

  /**
   * RelayServer's knob setters: a non-static one-argument mutator, either {@code setXxx(..)} or the
   * fluent {@code xxxMillis(..)} form this class uses for its timeouts. Reflection rather than a
   * hard-coded list, so a newly added knob is discovered instead of quietly missed.
   */
  private static Set<String> relayServerKnobs() {
    Set<String> out = new LinkedHashSet<>();
    for (Method m : RelayServer.class.getDeclaredMethods()) {
      if (Modifier.isStatic(m.getModifiers()) || m.getParameterCount() != 1) {
        continue;
      }
      if (m.isSynthetic()) {
        continue;
      }
      String n = m.getName();
      boolean setter = n.startsWith("set") && n.length() > 3 && Character.isUpperCase(n.charAt(3));
      boolean fluentKnob = n.toLowerCase(Locale.ROOT).endsWith("millis");
      if (setter || fluentKnob) {
        out.add(n);
      }
    }
    return out;
  }

  private static Set<String> settingsComponentNames() {
    Set<String> out = new LinkedHashSet<>();
    for (RecordComponent c : InboundN2nListener.Settings.class.getRecordComponents()) {
      out.add(c.getName());
    }
    return out;
  }

  private static Path repoRoot() {
    Path p = Paths.get("").toAbsolutePath();
    for (Path c = p; c != null; c = c.getParent()) {
      if (Files.isRegularFile(c.resolve("settings.gradle.kts"))) {
        return c;
      }
    }
    throw new IllegalStateException("repository root (settings.gradle.kts) not found from " + p);
  }

  private static List<Path> mainSources(Path root, String module) {
    Path dir = root.resolve(module).resolve("src/main/java");
    if (!Files.isDirectory(dir)) {
      return List.of();
    }
    try (Stream<Path> s = Files.walk(dir)) {
      return s.filter(Files::isRegularFile)
          .filter(f -> f.getFileName().toString().endsWith(".java"))
          .toList();
    } catch (IOException e) {
      throw new UncheckedIOException("walking " + dir + " failed", e);
    }
  }

  private static String read(Path f) {
    try {
      return Files.readString(f);
    } catch (IOException e) {
      throw new UncheckedIOException("reading " + f + " failed", e);
    }
  }
}
