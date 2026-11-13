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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.cli.CliFlag;
import com.zw3rk.bean.node.cli.CliTools;
import com.zw3rk.bean.node.cli.NodeFlags;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * The flag registry ({@link NodeFlags}) and the {@link NodeConfig} parser must name exactly the
 * same switches: no undocumented flag, no documented-but-unparsed flag. The parser keeps its typed
 * {@code switch}; this test is what keeps the registry (and so the man page and {@code --help})
 * honest.
 */
final class NodeFlagRegistryTest {

  private static final Path SOURCE =
      Path.of("src/main/java/com/zw3rk/bean/node/NodeConfig.java");

  /** Flags whose acceptance sets a JVM-wide property once; the source scan covers them. */
  private static final Set<String> NOT_PROBED =
      Set.of("--dns-resolver-threads", "--dns-timeout-ms", "--dns-nonblocking");

  private static Set<String> registryFlags() {
    Set<String> all = new TreeSet<>();
    for (CliFlag f : NodeFlags.FLAGS) {
      for (String s : f.spellings()) {
        assertTrue(all.add(s), "flag documented twice: " + s);
      }
    }
    return all;
  }

  /** Every string a {@code case "--x", "--y" ->} label of the parser's argv switch names. */
  private static Set<String> parserFlags() throws IOException {
    String src = Files.readString(SOURCE);
    int start = src.indexOf("public static NodeConfig parse(String[] args)");
    int end = src.indexOf("unknown argument: ", start);
    assertTrue(start > 0 && end > start, "parser region not found");
    Matcher labels = Pattern.compile("case\\s+((?:\"--[a-z0-9-]+\"\\s*,?\\s*)+)->")
        .matcher(src.substring(start, end));
    Set<String> flags = new TreeSet<>();
    while (labels.find()) {
      Matcher one = Pattern.compile("\"(--[a-z0-9-]+)\"").matcher(labels.group(1));
      while (one.find()) {
        flags.add(one.group(1));
      }
    }
    return flags;
  }

  @Test
  void registryNamesExactlyTheFlagsTheParserAccepts() throws IOException {
    Set<String> parser = parserFlags();
    Set<String> registry = registryFlags();
    Set<String> undocumented = new TreeSet<>(parser);
    undocumented.removeAll(registry);
    Set<String> unparsed = new TreeSet<>(registry);
    unparsed.removeAll(parser);
    assertEquals(Set.of(), undocumented, "parsed but not in the registry");
    assertEquals(Set.of(), unparsed, "in the registry but not parsed");
    assertTrue(parser.size() > 60, "the scan found only " + parser.size() + " flags");
  }

  @Test
  void parserAcceptsEveryRegisteredFlagAndRejectsAnUnregisteredOne() {
    for (String flag : registryFlags()) {
      if (NOT_PROBED.contains(flag)) {
        continue;
      }
      CliFlag spec = NodeFlags.FLAGS.stream().filter(f -> f.spellings().contains(flag)).findFirst().get();
      String[] args = spec.arg() == null ? new String[] {flag} : new String[] {flag, "x"};
      try {
        NodeConfig.parse(args);
      } catch (RuntimeException e) {
        // Any other failure (a bad value, a missing partner flag) means the flag was recognised.
        String m = String.valueOf(e.getMessage());
        assertFalse(m.startsWith("unknown argument"), flag + " is registered but unknown: " + m);
      }
    }
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class, () -> NodeConfig.parse(new String[] {"--no-such-flag"}));
    assertEquals("unknown argument: --no-such-flag", e.getMessage());
  }

  @Test
  void everyEnvironmentVariableTheParserReadsIsDocumented() throws IOException {
    String src = Files.readString(SOURCE);
    Set<String> read = new TreeSet<>();
    Matcher m = Pattern.compile("getenv\\(\"(BEAN_[A-Z0-9_]+)\"\\)").matcher(src);
    while (m.find()) {
      read.add(m.group(1));
    }
    Set<String> documented = new TreeSet<>();
    for (CliFlag f : NodeFlags.FLAGS) {
      if (f.env() != null) {
        documented.add(f.env());
      }
    }
    Set<String> missing = new TreeSet<>(read);
    missing.removeAll(documented);
    assertEquals(Set.of(), missing, "environment variables read but not documented");
    Set<String> stale = new TreeSet<>(documented);
    stale.removeAll(read);
    assertEquals(Set.of(), stale, "environment variables documented but not read");
  }

  @Test
  void everyFlagHasADescriptionAndAKnownSection() {
    Set<String> sections = new HashSet<>(NodeFlags.SECTIONS);
    for (CliFlag f : NodeFlags.FLAGS) {
      assertTrue(f.name().startsWith("--"), f.name());
      assertTrue(f.description().length() > 20, f.name() + " needs a description");
      assertTrue(sections.contains(f.section()), f.name() + " has unknown section " + f.section());
    }
  }

  @Test
  void helpListsEveryFlagUnderItsSection() {
    String help = CliTools.NODE.helpText();
    for (CliFlag f : NodeFlags.FLAGS) {
      for (String s : f.spellings()) {
        assertTrue(help.contains(s), "--help omits " + s);
      }
      assertTrue(help.contains("\n" + f.section() + ":\n"), "--help omits section " + f.section());
    }
  }

  @Test
  void helpRequestIsOnlyTheSoleHelpArgument() {
    assertTrue(FullNodeMain.isHelpRequest(new String[] {"--help"}));
    assertTrue(FullNodeMain.isHelpRequest(new String[] {"-h"}));
    assertFalse(FullNodeMain.isHelpRequest(new String[] {}));
    assertFalse(FullNodeMain.isHelpRequest(new String[] {"--network", "--help"}));
    // the parser itself is unchanged: --help is still an unknown argument there
    assertThrows(IllegalArgumentException.class, () -> NodeConfig.parse(new String[] {"--help"}));
  }

  @Test
  void everyPageListsItsFlagsOnlyOnce() {
    for (var tool : CliTools.ALL) {
      List<String> seen = new ArrayList<>();
      for (CliFlag f : tool.flags()) {
        for (String s : f.spellings()) {
          assertFalse(seen.contains(s), tool.page() + " repeats " + s);
          seen.add(s);
        }
      }
    }
  }

  @Test
  void otherMainsRegistriesMatchTheirParsers() throws IOException {
    for (var tool : CliTools.ALL) {
      if (tool == CliTools.NODE) {
        continue;
      }
      Path file = Path.of("src/main/java/" + tool.mainClass().replace('.', '/') + ".java");
      Set<String> parsed = new TreeSet<>();
      Matcher m = Pattern.compile("case\\s+\"(--[a-z0-9-]+)\"\\s*->").matcher(Files.readString(file));
      while (m.find()) {
        parsed.add(m.group(1));
      }
      Set<String> documented = new TreeSet<>();
      tool.flags().forEach(f -> documented.addAll(f.spellings()));
      assertEquals(parsed, documented, tool.page() + " registry vs " + file);
    }
  }
}
