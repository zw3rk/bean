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

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Function;

/**
 * The network's published node configuration (cardano-node's {@code config.json}), found and
 * parsed ONCE at boot and shared by every reader of a node setting bean honours (rc-2026w44: {@code
 * LeiosAdaptiveEndorsements}, {@code EgressBudgetMbps}, {@code TxSubmissionLogicVersion}, {@code
 * TxSubmissionInitDelay}).
 *
 * <p><b>Which file.</b> {@code --node-config <file>}, else {@code
 * -Dcardano.bean.nodeConfig=<file>}, else the {@code config.json} beside {@code --shelley-genesis}
 * (the convention the conway and dijkstra geneses follow), else none. A named file must exist; a
 * missing sibling is simply absent.
 *
 * <p><b>Who refuses.</b> This class only finds the file and parses the JSON document. It never
 * throws: a file it cannot use is {@link State#FAILED} with the reason. Each setting's reader keeps
 * its own rule for that case and for its key's type: the tx-submission selection and the egress
 * budget refuse boot ({@link #requireUsable}), the EB sizing reads as off with a WARNING.
 *
 * @param state what was found
 * @param source the file read or looked for, or a note why none was ({@code "none"}); the boot
 *     lines name it
 * @param keys the document's top-level object ({@link State#LOADED}), else empty
 * @param problem why a named or present file could not be used ({@link State#FAILED}), else null
 */
public record NodeConfigFile(State state, String source, Map<?, ?> keys, String problem) {

  /** {@code -Dcardano.bean.nodeConfig=<file>}: the node configuration to read. */
  public static final String PROPERTY = "cardano.bean.nodeConfig";

  /** The sibling of the shelley genesis read when nothing names a file. */
  public static final String FILE_NAME = "config.json";

  /** What was found. */
  public enum State {
    /** Nothing to look at: no file named and no shelley genesis. */
    NONE,
    /** No {@code config.json} beside the shelley genesis. */
    ABSENT,
    /** A JSON object was read. */
    LOADED,
    /** A named or present file could not be used; {@link #problem} says why. */
    FAILED
  }

  /** No node configuration at all. */
  public static final NodeConfigFile NONE = new NodeConfigFile(State.NONE, "none", Map.of(), null);

  public NodeConfigFile {
    keys = keys == null ? Map.of() : keys;
  }

  /** Whether a JSON object was read. */
  public boolean loaded() {
    return state == State.LOADED;
  }

  /** The top-level value for {@code key} ({@code null} when absent, null, or nothing loaded). */
  public Object get(String key) {
    return keys.get(key);
  }

  /**
   * This document, unless it is {@link State#FAILED}: then the boot refuses.
   *
   * @throws IllegalArgumentException for a file that could not be used
   */
  public NodeConfigFile requireUsable() {
    if (state == State.FAILED) {
      throw new IllegalArgumentException("node config " + source + ": " + problem);
    }
    return this;
  }

  /** The boot-line spelling. */
  public String describe() {
    return switch (state) {
      case NONE -> "node config: none (no --node-config, -D" + PROPERTY + " or shelley genesis)";
      case ABSENT -> "node config: none (" + source + " not found)";
      case LOADED -> "node config: " + source;
      case FAILED -> "node config: " + source + " UNUSABLE (" + problem + ")";
    };
  }

  /** The {@code config.json} beside {@code shelleyGenesis}, absolute; null without one. */
  public static Path sibling(Path shelleyGenesis) {
    if (shelleyGenesis == null) {
      return null;
    }
    Path dir = shelleyGenesis.toAbsolutePath().getParent();
    return dir == null ? null : dir.resolve(FILE_NAME);
  }

  /**
   * Find and read the node configuration.
   *
   * @param cliFile {@code --node-config}, or null
   * @param props the property lookup ({@code System::getProperty} at boot)
   * @param shelleyGenesis {@code --shelley-genesis}, or null
   */
  public static NodeConfigFile locate(
      Path cliFile, Function<String, String> props, Path shelleyGenesis) {
    if (cliFile != null) {
      return read(cliFile, "--node-config");
    }
    String named = props.apply(PROPERTY);
    if (named != null && !named.isBlank()) {
      Path file;
      try {
        file = Path.of(named.trim());
      } catch (InvalidPathException e) {
        return new NodeConfigFile(
            State.FAILED,
            named,
            Map.of(),
            "-D" + PROPERTY + " is not a valid path: " + e.getMessage());
      }
      return read(file, "-D" + PROPERTY);
    }
    Path sibling = sibling(shelleyGenesis);
    if (sibling == null) {
      return NONE;
    }
    if (!Files.isRegularFile(sibling)) {
      return new NodeConfigFile(State.ABSENT, sibling.toString(), Map.of(), null);
    }
    return read(sibling, null);
  }

  /**
   * Read a file that must exist.
   *
   * @param namedBy the flag that named it ({@code --node-config}, {@code
   *     -Dcardano.bean.nodeConfig}) for the problem text, or null for the shelley genesis' sibling
   */
  public static NodeConfigFile read(Path file, String namedBy) {
    if (!Files.isRegularFile(file) || !Files.isReadable(file)) {
      return new NodeConfigFile(
          State.FAILED,
          file.toString(),
          Map.of(),
          namedBy == null ? "not readable" : namedBy + " names a file that is not readable");
    }
    String json;
    try {
      json = Files.readString(file);
    } catch (IOException | RuntimeException e) {
      return new NodeConfigFile(State.FAILED, file.toString(), Map.of(), "unreadable: " + e);
    }
    return parse(json, file.toString());
  }

  /** Parse a node configuration document read from {@code source}. */
  public static NodeConfigFile parse(String json, String source) {
    Object root;
    try {
      root = DiagnosticsJson.parse(json);
    } catch (RuntimeException e) {
      return new NodeConfigFile(State.FAILED, source, Map.of(), "unparseable: " + e);
    }
    if (!(root instanceof Map<?, ?> m)) {
      return new NodeConfigFile(State.FAILED, source, Map.of(), "not a JSON object");
    }
    return new NodeConfigFile(State.LOADED, source, m, null);
  }
}
