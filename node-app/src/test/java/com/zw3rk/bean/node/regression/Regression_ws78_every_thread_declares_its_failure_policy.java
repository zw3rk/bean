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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * WS78 — <b>every thread the node starts declares what an unhandled failure on it does</b>.
 *
 * <p>The owner decision (2026-10-01) mirrors upstream: a node-wide thread's unhandled failure halts
 * the node ({@code NodeFatal.HANDLER}), a per-connection thread's ends that connection ({@code
 * PeerThreadFailures}). Each thread gets one of the two as its uncaught-exception handler where it
 * is created. A thread created without one falls back to the JVM default, which only prints a line:
 * the WS77 "thread death" class. This check finds every {@code Thread.ofVirtual()}, {@code
 * Thread.ofPlatform()} and {@code new Thread(} in the production sources of the thread-owning
 * modules and requires a handler in the same builder chain (or a {@code
 * setUncaughtExceptionHandler} right after it), unless the site is listed in {@link #EXEMPT} with
 * its reason. An exemption that no longer matches anything fails too, so the list cannot rot.
 *
 * <p>Like the L-CERT posture check, this is not a Java parser: comments are removed, then the
 * builder chain up to its {@code .start(}, {@code .unstarted(} or {@code .factory()} is searched.
 */
final class Regression_ws78_every_thread_declares_its_failure_policy {

  /** Production roots of the modules that start threads, relative to the node-app project. */
  private static final List<String> ROOTS =
      List.of(
          "../network-mux/src/main/java",
          "../network-protocols/src/main/java",
          "../node-diffusion/src/main/java",
          "../storage/src/main/java",
          "../consensus/src/main/java",
          "src/main/java");

  /**
   * Sites exempt from the rule, as {@code path-suffix} (every site in the file or directory) or
   * {@code path-suffix#text} (the site whose line contains {@code text}), with the reason.
   */
  private static final Map<String, String> EXEMPT = new LinkedHashMap<>();

  static {
    EXEMPT.put(
        "com/zw3rk/bean/node/sync/",
        "tool entry points (FromGenesisSyncMain, TurboChunkSyncMain), not the node");
    EXEMPT.put("com/zw3rk/bean/node/replay/", "tool entry points (GenesisReplayMain, soaks)");
    EXEMPT.put(
        "com/zw3rk/bean/node/Main.java",
        "the make-run diagnostic follower; its only thread is a shutdown hook");
    EXEMPT.put(
        "com/zw3rk/bean/node/leios/LeiosFollowMain.java",
        "the --leios-follow tool entry point, not FullNodeMain");
    EXEMPT.put(
        "com/zw3rk/bean/node/forge/ForgeServeMain.java",
        "the forgeServe tool entry point; its only thread is a shutdown hook");
    EXEMPT.put(
        "com/zw3rk/bean/node/ServeStage.java#new Thread(",
        "the shutdown hook: it runs during JVM shutdown, when NodeFatal does not halt");
    EXEMPT.put(
        "com/zw3rk/bean/node/FullNodeMain.java#new Thread(",
        "the shutdown step worker: the bounded runner already catches per-step RuntimeException"
            + " and Error, counts and logs them, and runs the steps after it — a NodeFatal halt"
            + " handler would skip the remaining closes instead");
    EXEMPT.put(
        "com/zw3rk/bean/network/mux/NodeFatal.java#new Thread(",
        "the shutdown probe: never started");
    EXEMPT.put(
        "com/zw3rk/bean/network/protocols/n2c/NodeToClientSession.java#n2c-handshake",
        "a client-side worker running a FutureTask: FutureTask.run captures every Throwable and"
            + " get() hands it to the caller; used by tools, not the node");
  }

  private record Site(String path, int line, String text) {
    @Override
    public String toString() {
      return path + ":" + line + ": " + text;
    }
  }

  private static final Pattern CREATION =
      Pattern.compile("Thread\\.ofVirtual\\(\\)|Thread\\.ofPlatform\\(\\)|new Thread\\(");
  private static final Pattern TERMINATOR =
      Pattern.compile("\\.(start|unstarted)\\(|\\.factory\\(\\)");

  @Test
  void everyThreadTheNodeStartsHasAFailureHandler() throws IOException {
    List<Site> unhandled = new ArrayList<>();
    Set<String> usedExemptions = new TreeSet<>();
    int sites = 0;
    for (String root : ROOTS) {
      Path dir = Path.of(root);
      assertTrue(Files.isDirectory(dir), "missing source root " + dir.toAbsolutePath());
      List<Path> files;
      try (Stream<Path> walk = Files.walk(dir)) {
        files = walk.filter(p -> p.toString().endsWith(".java")).sorted().toList();
      }
      for (Path file : files) {
        String rel = dir.relativize(file).toString().replace('\\', '/');
        String src = stripComments(Files.readString(file, StandardCharsets.UTF_8));
        String[] lines = src.split("\n", -1);
        Matcher m = CREATION.matcher(src);
        while (m.find()) {
          sites++;
          int line = lineOf(src, m.start());
          String text = lines[line - 1].strip();
          if (declaresHandler(src, m)) {
            continue;
          }
          String exemption = exemptionFor(rel, text);
          if (exemption != null) {
            usedExemptions.add(exemption);
            continue;
          }
          unhandled.add(new Site(rel, line, text));
        }
      }
    }
    assertTrue(sites > 80, "the scan found the node's thread sites (" + sites + ")");
    assertEquals(
        List.of(),
        unhandled,
        "a thread without a WS78 failure handler (NodeFatal.HANDLER for node-wide,"
            + " PeerThreadFailures for per-connection), or an EXEMPT entry with its reason");
    Set<String> stale = new TreeSet<>(EXEMPT.keySet());
    stale.removeAll(usedExemptions);
    assertEquals(Set.of(), stale, "EXEMPT entries that no longer match a site");
  }

  private static boolean declaresHandler(String src, Matcher creation) {
    String tail = src.substring(creation.start(), Math.min(src.length(), creation.start() + 900));
    if (creation.group().startsWith("new Thread")) {
      return tail.contains("setUncaughtExceptionHandler(");
    }
    Matcher end = TERMINATOR.matcher(tail);
    String chain = end.find() ? tail.substring(0, end.end()) : tail;
    if (chain.contains(".uncaughtExceptionHandler(")) {
      return true;
    }
    // Created unstarted, then given its handler before start (ChainDb's and the pruner's threads).
    return chain.endsWith(".unstarted(") && tail.contains("setUncaughtExceptionHandler(");
  }

  private static String exemptionFor(String rel, String text) {
    for (String key : EXEMPT.keySet()) {
      int hash = key.indexOf('#');
      String path = hash < 0 ? key : key.substring(0, hash);
      boolean pathMatches = path.endsWith("/") ? rel.contains(path) : rel.endsWith(path);
      if (pathMatches && (hash < 0 || text.contains(key.substring(hash + 1)))) {
        return key;
      }
    }
    return null;
  }

  private static int lineOf(String src, int offset) {
    int line = 1;
    for (int i = 0; i < offset; i++) {
      if (src.charAt(i) == '\n') {
        line++;
      }
    }
    return line;
  }

  /** Remove {@code //} and block comments, keeping string literals and line structure. */
  static String stripComments(String src) {
    StringBuilder out = new StringBuilder(src.length());
    boolean inBlock = false;
    for (String line : src.split("\n", -1)) {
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
        } else if (line.charAt(i) == '"') {
          int j = i + 1;
          while (j < line.length() && line.charAt(j) != '"') {
            j += line.charAt(j) == '\\' ? 2 : 1;
          }
          out.append(line, i, Math.min(line.length(), j + 1));
          i = j + 1;
        } else {
          out.append(line.charAt(i));
          i++;
        }
      }
      out.append('\n');
    }
    return out.toString();
  }
}
