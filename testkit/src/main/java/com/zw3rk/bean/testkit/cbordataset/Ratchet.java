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
package com.zw3rk.bean.testkit.cbordataset;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * The ratchet of acknowledged divergences (CBD rule 8), one file per rule: {@code
 * <dir>/<era>/<rule>.txt}, one tab-separated line per divergence:
 *
 * <pre>
 *   &lt;sample id&gt; TAB &lt;expected verdict&gt; TAB &lt;bean outcome&gt; TAB &lt;note&gt; TAB &lt;status&gt;
 * </pre>
 *
 * The check passes only when the actual divergence set EQUALS the acknowledged set: a new
 * divergence fails, and so does an entry that no longer diverges. The status is the triage state
 * ({@code UNTRIAGED} for a baseline) and is not part of the comparison.
 */
final class Ratchet {

  /** The triage state of an acknowledged divergence. */
  enum Status {
    UNTRIAGED,
    BUG,
    ACCEPTED
  }

  private static final int MAX_LISTED = 40;

  private Ratchet() {}

  /** Every way the actual divergences differ from the acknowledged files; empty when exact. */
  static List<String> problems(Path dir, EraResult result) {
    String era = result.context().era();
    List<String> problems = new ArrayList<>();
    Map<String, Map<String, Status>> acknowledged = load(dir.resolve(era), problems);
    for (Map.Entry<String, RuleResult> e : result.rules().entrySet()) {
      String rule = e.getKey();
      Set<String> actual = new TreeSet<>();
      e.getValue().divergences().forEach(d -> actual.add(d.key()));
      Set<String> ack = acknowledged.getOrDefault(rule, Map.of()).keySet();
      list(problems, era + "/" + rule + ": NEW divergence (not acknowledged)", actual, ack);
      list(problems, era + "/" + rule + ": STALE entry (no longer diverges)", ack, actual);
    }
    for (String rule : acknowledged.keySet()) {
      if (!result.rules().containsKey(rule)) {
        problems.add(era + "/" + rule + ": acknowledged file for a rule that is not in the corpus");
      }
    }
    return problems;
  }

  private static void list(
      List<String> problems, String heading, Set<String> in, Set<String> notIn) {
    List<String> diff = new ArrayList<>();
    for (String k : in) {
      if (!notIn.contains(k)) {
        diff.add(k.replace('\t', ' '));
      }
    }
    if (diff.isEmpty()) {
      return;
    }
    problems.add(heading + ": " + diff.size());
    for (int i = 0; i < Math.min(MAX_LISTED, diff.size()); i++) {
      problems.add("    " + diff.get(i));
    }
    if (diff.size() > MAX_LISTED) {
      problems.add("    ... and " + (diff.size() - MAX_LISTED) + " more");
    }
  }

  /** Read every acknowledged file of one era: rule to (key to status). */
  private static Map<String, Map<String, Status>> load(Path eraDir, List<String> problems) {
    Map<String, Map<String, Status>> out = new TreeMap<>();
    if (!Files.isDirectory(eraDir)) {
      return out;
    }
    try (Stream<Path> files = Files.list(eraDir)) {
      for (Path f :
          (Iterable<Path>) files.filter(p -> p.toString().endsWith(".txt")).sorted()::iterator) {
        String rule = f.getFileName().toString().replaceFirst("\\.txt$", "");
        Map<String, Status> entries = new LinkedHashMap<>();
        int lineNo = 0;
        for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
          lineNo++;
          if (line.isBlank() || line.startsWith("#")) {
            continue;
          }
          String[] c = line.split("\t", -1);
          if (c.length != 5) {
            problems.add(f + ":" + lineNo + ": expected 5 tab-separated fields, got " + c.length);
            continue;
          }
          Status status;
          try {
            status = Status.valueOf(c[4]);
          } catch (IllegalArgumentException e) {
            problems.add(f + ":" + lineNo + ": unknown status " + c[4]);
            continue;
          }
          String key = c[0] + "\t" + c[1] + "\t" + c[2] + "\t" + c[3];
          if (entries.put(key, status) != null) {
            problems.add(f + ":" + lineNo + ": duplicate entry " + c[0]);
          }
        }
        out.put(rule, entries);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return out;
  }

  /**
   * Rewrite the era's acknowledged files from this run. An entry that stays keeps its status; a new
   * one is {@code UNTRIAGED}; a rule with no divergence has no file.
   */
  static void writeBaseline(Path dir, EraResult result) {
    String era = result.context().era();
    Path eraDir = dir.resolve(era);
    List<String> ignored = new ArrayList<>();
    Map<String, Map<String, Status>> previous = load(eraDir, ignored);
    // Stage every replacement as a ".tmp" sibling first and only then swap: a failure while
    // writing must not have deleted the triaged (BUG/ACCEPTED) entries it was about to carry
    // over (ZD236).
    Map<Path, Path> staged = new java.util.LinkedHashMap<>();
    try {
      Files.createDirectories(eraDir);
      for (Map.Entry<String, RuleResult> e : result.rules().entrySet()) {
        Map<String, Divergence> byKey = new TreeMap<>();
        e.getValue().divergences().forEach(d -> byKey.put(d.key(), d));
        if (byKey.isEmpty()) {
          continue;
        }
        Map<String, Status> before = previous.getOrDefault(e.getKey(), Map.of());
        StringBuilder b = new StringBuilder();
        b.append("# Acknowledged divergences of ")
            .append(era)
            .append('/')
            .append(e.getKey())
            .append(".\n");
        b.append("# sample id <TAB> expected <TAB> bean outcome <TAB> note <TAB> status\n");
        for (String key : byKey.keySet()) {
          b.append(key)
              .append('\t')
              .append(before.getOrDefault(key, Status.UNTRIAGED))
              .append('\n');
        }
        Path target = eraDir.resolve(e.getKey() + ".txt");
        Path tmp = eraDir.resolve(e.getKey() + ".txt.tmp");
        staged.put(tmp, target);
        Files.writeString(tmp, b.toString(), StandardCharsets.UTF_8);
      }
      List<Path> old;
      try (Stream<Path> files = Files.list(eraDir)) {
        old = files.filter(p -> p.toString().endsWith(".txt")).toList();
      }
      for (Path f : old) {
        if (!staged.containsValue(f)) {
          Files.delete(f); // a rule that no longer diverges has no file
        }
      }
      for (Map.Entry<Path, Path> m : staged.entrySet()) {
        Files.move(
            m.getKey(),
            m.getValue(),
            java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            java.nio.file.StandardCopyOption.ATOMIC_MOVE);
      }
    } catch (IOException ex) {
      for (Path tmp : staged.keySet()) {
        try {
          Files.deleteIfExists(tmp);
        } catch (IOException ignoredCleanup) {
          // best effort; the acknowledged files themselves were not touched yet
        }
      }
      throw new UncheckedIOException(ex);
    }
  }
}
