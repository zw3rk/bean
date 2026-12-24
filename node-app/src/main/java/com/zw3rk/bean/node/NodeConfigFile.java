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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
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

  private static final System.Logger LOG = System.getLogger(NodeConfigFile.class.getName());

  /** Logged once when a format-4 ({@code Testing}) Dijkstra genesis location is used. */
  private static final java.util.concurrent.atomic.AtomicBoolean LEGACY_LOCATION_WARNED =
      new java.util.concurrent.atomic.AtomicBoolean();

  /** {@code -Dcardano.bean.nodeConfig=<file>}: the node configuration to read. */
  public static final String PROPERTY = "cardano.bean.nodeConfig";

  /** The sibling of the shelley genesis read when nothing names a file. */
  public static final String FILE_NAME = "config.json";

  /** {@code config.json} key naming the byron genesis file (Item 4). */
  public static final String BYRON_GENESIS_FILE = "ByronGenesisFile";

  /** {@code config.json} key naming the shelley genesis file (Item 4). */
  public static final String SHELLEY_GENESIS_FILE = "ShelleyGenesisFile";

  /** {@code config.json} key naming the alonzo genesis file (Item 4). */
  public static final String ALONZO_GENESIS_FILE = "AlonzoGenesisFile";

  /** {@code config.json} key naming the conway genesis file (Item 4). */
  public static final String CONWAY_GENESIS_FILE = "ConwayGenesisFile";

  /** {@code config.json} key naming the dijkstra genesis file (Item 4). */
  public static final String DIJKSTRA_GENESIS_FILE = "DijkstraGenesisFile";

  /** {@code config.json} key pinning the byron genesis hash (Item 5). */
  public static final String BYRON_GENESIS_HASH = "ByronGenesisHash";

  /** {@code config.json} key pinning the shelley genesis Blake2b-256 (Item 5). */
  public static final String SHELLEY_GENESIS_HASH = "ShelleyGenesisHash";

  /** {@code config.json} key pinning the alonzo genesis Blake2b-256 (Item 5). */
  public static final String ALONZO_GENESIS_HASH = "AlonzoGenesisHash";

  /** {@code config.json} key pinning the conway genesis Blake2b-256 (Item 5). */
  public static final String CONWAY_GENESIS_HASH = "ConwayGenesisHash";

  /** {@code config.json} key pinning the dijkstra genesis Blake2b-256 (Item 5). */
  public static final String DIJKSTRA_GENESIS_HASH = "DijkstraGenesisHash";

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
   * A declared {@code *GenesisHash} mismatch: the operator pinned a genesis file this process did
   * not load. An unchecked {@link IllegalArgumentException} so callers whose contract degrades on
   * {@link IOException} / ordinary parse failures ({@link FromGenesisParamFollower}, {@link
   * GovernanceBoot#loadConwayGenesis}) still refuse the boot instead of silently following a
   * different genesis: every one of them rethrows this past its lenient catch.
   */
  public static final class GenesisHashMismatchException extends IllegalArgumentException {
    GenesisHashMismatchException(String message) {
      super(message);
    }
  }

  /**
   * The trimmed non-blank string value of {@code key}, or empty when the key is absent, null,
   * blank, or not a string.
   */
  public Optional<String> textValue(String key) {
    Object v = keys.get(key);
    if (!(v instanceof String s) || s.isBlank()) {
      return Optional.empty();
    }
    return Optional.of(s.trim());
  }

  /**
   * The {@code cardano-config} format version of this document (top-level {@code "Version"}), or
   * {@code -1} when absent or not a number. cardano-node 12.0.0 ships format 5 ({@code #6819}):
   * the Dijkstra genesis keys live under {@code Configuration.Protocol}; format 4 put them under
   * {@code Configuration.Testing}. Bean accepts both (see {@link #dijkstraGenesisFileValue()}).
   */
  public int formatVersion() {
    Object v = keys.get("Version");
    if (v instanceof Number n) {
      return n.intValue();
    }
    return -1;
  }

  /**
   * The trimmed non-blank string value of {@code key} under {@code Configuration.<section>}
   * (e.g. {@code Protocol} or {@code Testing}), or empty when the document has no such nested
   * object or the value is absent/null/blank/not a string.
   */
  public Optional<String> sectionTextValue(String section, String key) {
    Object configuration = keys.get("Configuration");
    if (!(configuration instanceof Map<?, ?> sections)) {
      return Optional.empty();
    }
    Object sec = sections.get(section);
    if (!(sec instanceof Map<?, ?> entries)) {
      return Optional.empty();
    }
    Object v = entries.get(key);
    if (!(v instanceof String str) || str.isBlank()) {
      return Optional.empty();
    }
    return Optional.of(str.trim());
  }

  /**
   * The document's {@code DijkstraGenesisFile} wherever this format puts it, in precedence order:
   * format 5 {@code Configuration.Protocol} first, then the format-4 {@code Configuration.Testing}
   * location (deprecated — logged once, still honoured, matching cardano-config 5's in-memory
   * migration of older documents in cardano-node 12.0.0 {@code #6821}), then a top-level key
   * (bean's flat synthetic configs).
   */
  public Optional<String> dijkstraGenesisFileValue() {
    Optional<String> v5 = sectionTextValue("Protocol", DIJKSTRA_GENESIS_FILE);
    if (v5.isPresent()) {
      return v5;
    }
    Optional<String> v4 = sectionTextValue("Testing", DIJKSTRA_GENESIS_FILE);
    if (v4.isPresent()) {
      warnLegacyDijkstraLocation();
      return v4;
    }
    return textValue(DIJKSTRA_GENESIS_FILE);
  }

  /**
   * The document's {@code DijkstraGenesisHash} with the same precedence as {@link
   * #dijkstraGenesisFileValue()}: {@code Protocol} (format 5), then {@code Testing} (format 4,
   * deprecated), then top-level. The two keys are read independently, so a document that splits
   * them across sections resolves each from the highest-precedence location that carries it.
   */
  public Optional<String> dijkstraGenesisHashValue() {
    // File and hash pair from the SAME section: a format-5 Protocol.DijkstraGenesisFile must
    // never be verified against a stale format-4 Testing.DijkstraGenesisHash left in the
    // document (and vice versa). The section is chosen by where the FILE resolves; a hash
    // declared in a lower-precedence section for a different file is not this file's pin.
    if (sectionTextValue("Protocol", DIJKSTRA_GENESIS_FILE).isPresent()) {
      return sectionTextValue("Protocol", DIJKSTRA_GENESIS_HASH);
    }
    if (sectionTextValue("Testing", DIJKSTRA_GENESIS_FILE).isPresent()) {
      Optional<String> v4 = sectionTextValue("Testing", DIJKSTRA_GENESIS_HASH);
      if (v4.isPresent()) {
        warnLegacyDijkstraLocation();
      }
      return v4;
    }
    if (textValue(DIJKSTRA_GENESIS_FILE).isPresent()) {
      return textValue(DIJKSTRA_GENESIS_HASH);
    }
    Optional<String> v5 = sectionTextValue("Protocol", DIJKSTRA_GENESIS_HASH);
    if (v5.isPresent()) {
      return v5;
    }
    Optional<String> v4 = sectionTextValue("Testing", DIJKSTRA_GENESIS_HASH);
    if (v4.isPresent()) {
      warnLegacyDijkstraLocation();
      return v4;
    }
    return textValue(DIJKSTRA_GENESIS_HASH);
  }

  /**
   * The trimmed non-blank string value of a genesis {@code key} in cardano-config format 5's
   * location ({@code Configuration.Protocol}) with fallback to the top-level key (bean's flat
   * synthetic configs and pre-v5 documents). In format 5 ALL {@code *GenesisFile}/{@code
   * *GenesisHash} keys live under {@code Configuration.Protocol} (official {@code
   * mainnet-config.json} at cardano-node 12.0.0 carries none at the top level), so every genesis
   * resolution and hash check routes through here rather than {@link #textValue} alone. The
   * Dijkstra pair is the one exception with its own three-location rule ({@link
   * #dijkstraGenesisFileValue()}).
   */
  public Optional<String> protocolTextValue(String key) {
    return sectionTextValue("Protocol", key).or(() -> textValue(key));
  }

  /** Tests only: re-arm the once-per-process legacy-location warning. */
  static void resetLegacyLocationWarningForTesting() {
    LEGACY_LOCATION_WARNED.set(false);
  }

  private static void warnLegacyDijkstraLocation() {
    if (LEGACY_LOCATION_WARNED.compareAndSet(false, true)) {
      LOG.log(
          System.Logger.Level.WARNING,
          "node config: DijkstraGenesisFile/Hash read from Configuration.Testing (cardano-config "
              + "format 4, deprecated in 12.0.0); move them to Configuration.Protocol (format 5)");
    }
  }

  /**
   * The directory holding this config document (the parent of {@link #source}), or null when the
   * document was never read from a file. Custom {@code *GenesisFile} names resolve against this
   * directory unless absolute.
   */
  public Path configDir() {
    if (!loaded()) {
      return null;
    }
    try {
      Path dir = Path.of(source).toAbsolutePath().getParent();
      return dir;
    } catch (RuntimeException e) {
      return null;
    }
  }

  /**
   * Resolve a genesis file (Item 4): the {@code config.json} {@code fileKey} first — relative to
   * this document's directory unless absolute — falling back to {@code defaultName} beside {@code
   * shelleyGenesisFile} when the key is absent or blank. Null only when the key is absent and
   * there is no shelley genesis to resolve a sibling from.
   */
  public Path resolveGenesisFile(
      String fileKey, String defaultName, Path shelleyGenesisFile) {
    Optional<String> configured = protocolTextValue(fileKey);
    if (configured.isPresent()) {
      Path named = Path.of(configured.get());
      if (named.isAbsolute()) {
        return named;
      }
      Path dir = configDir();
      if (dir != null) {
        return dir.resolve(named);
      }
      if (shelleyGenesisFile != null) {
        Path base = shelleyGenesisFile.toAbsolutePath().getParent();
        if (base != null) {
          return base.resolve(named);
        }
      }
      return named;
    }
    if (shelleyGenesisFile == null) {
      return null;
    }
    return shelleyGenesisFile.resolveSibling(defaultName);
  }

  /**
   * Resolve the Dijkstra genesis file with the format-5/4 precedence of {@link
   * #dijkstraGenesisFileValue()}: a configured value resolves relative to this document's
   * directory (or the shelley genesis' directory) unless absolute; otherwise the {@code
   * defaultName} sibling of {@code shelleyGenesisFile}.
   */
  public Path resolveDijkstraGenesisFile(String defaultName, Path shelleyGenesisFile) {
    Optional<String> configured = dijkstraGenesisFileValue();
    if (configured.isPresent()) {
      Path named = Path.of(configured.get());
      if (named.isAbsolute()) {
        return named;
      }
      Path dir = configDir();
      if (dir != null) {
        return dir.resolve(named);
      }
      if (shelleyGenesisFile != null) {
        Path base = shelleyGenesisFile.toAbsolutePath().getParent();
        if (base != null) {
          return base.resolve(named);
        }
      }
      return named;
    }
    if (shelleyGenesisFile == null) {
      return null;
    }
    return shelleyGenesisFile.resolveSibling(defaultName);
  }

  /**
   * Fail closed when this document declares a {@code DijkstraGenesisHash} (in whichever section
   * the format uses — {@link #dijkstraGenesisHashValue()}) that is not the Blake2b-256 of {@code
   * rawBytes}. Absent declarations pass silently, as {@link #verifyGenesisHash} does.
   */
  public void verifyDijkstraGenesisHash(byte[] rawBytes, String fileLabel) {
    if (!loaded() || rawBytes == null) {
      return;
    }
    Optional<String> declared = dijkstraGenesisHashValue();
    if (declared.isEmpty()) {
      return;
    }
    String actual = HexFormat.of().formatHex(Blake2b.hash256(rawBytes));
    if (!declared.get().equalsIgnoreCase(actual)) {
      throw new GenesisHashMismatchException(
          "genesis hash mismatch for "
              + fileLabel
              + ": config.json declares "
              + DIJKSTRA_GENESIS_HASH
              + " "
              + declared.get()
              + " but the file's Blake2b-256 is "
              + actual
              + " — refusing to follow a different genesis than the operator pinned");
    }
  }

  /**
   * Read the Dijkstra genesis file's raw bytes through the format-5/4 resolution above, failing
   * closed on a declared hash mismatch.
   *
   * @throws IOException when no source resolves or the file cannot be read
   * @throws GenesisHashMismatchException when the declared hash mismatches
   */
  public byte[] readDijkstraGenesisBytes(String defaultName, Path shelleyGenesisFile)
      throws IOException {
    boolean configured = dijkstraGenesisFileValue().isPresent();
    Path file;
    try {
      file = resolveDijkstraGenesisFile(defaultName, shelleyGenesisFile);
    } catch (RuntimeException e) {
      throw new IOException(DIJKSTRA_GENESIS_FILE + " is not a valid path: " + e.getMessage(), e);
    }
    if (file == null || !Files.isReadable(file)) {
      if (!configured) {
        throw new IOException(defaultName + " is missing beside the shelley genesis");
      }
      throw new IOException(DIJKSTRA_GENESIS_FILE + " names " + file + " which is not readable");
    }
    byte[] bytes = Files.readAllBytes(file);
    verifyDijkstraGenesisHash(bytes, file.toString());
    return bytes;
  }

  /**
   * Read a genesis file's raw bytes (Item 4 + 5): resolve via {@link #resolveGenesisFile}, read,
   * and fail closed when the declared {@code hashKey} mismatches.
   *
   * @throws IOException when no source resolves or the file cannot be read; an explicitly named
   *     but unreadable file is named, while an absent default sibling keeps the historical
   *     "missing beside the shelley genesis" wording
   * @throws GenesisHashMismatchException when the declared hash mismatches the raw bytes
   */
  public byte[] readGenesisBytes(
      String fileKey, String defaultName, Path shelleyGenesisFile, String hashKey)
      throws IOException {
    boolean configured = protocolTextValue(fileKey).isPresent();
    Path file;
    try {
      file = resolveGenesisFile(fileKey, defaultName, shelleyGenesisFile);
    } catch (RuntimeException e) {
      throw new IOException(fileKey + " is not a valid path: " + e.getMessage(), e);
    }
    if (file == null || !Files.isReadable(file)) {
      if (!configured) {
        throw new IOException(defaultName + " is missing beside the shelley genesis");
      }
      throw new IOException(fileKey + " names " + file + " which is not readable");
    }
    byte[] bytes = Files.readAllBytes(file);
    verifyGenesisHash(this, hashKey, bytes, file.toString());
    return bytes;
  }

  /**
   * Fail closed when {@code config.json} declares {@code hashKey} and it is not the Blake2b-256
   * of the loaded file's raw bytes (Item 5): the operator pinned a different genesis than the
   * process loaded. Absent/blank keys (or an unloaded config) pass silently, so existing
   * synthetic configs without hashes behave exactly as before. {@code ByronGenesisHash} is
   * deliberately never verified here: upstream hashes the canonical JSON, not the raw bytes, and
   * bean loads no Byron genesis on this path.
   *
   * @param config the located node config, or null
   * @param hashKey the {@code *GenesisHash} key, e.g. {@link #SHELLEY_GENESIS_HASH}
   * @param rawBytes the genesis file's raw bytes as read from disk
   * @param fileLabel the file for the refusal message (a path)
   * @throws GenesisHashMismatchException on mismatch (compared case-insensitively: an uppercase
   *     declaration matches the lowercase digest)
   */
  public static void verifyGenesisHash(
      NodeConfigFile config, String hashKey, byte[] rawBytes, String fileLabel) {
    if (config == null || !config.loaded() || rawBytes == null) {
      return;
    }
    Optional<String> declared = config.protocolTextValue(hashKey);
    if (declared.isEmpty()) {
      return;
    }
    String expected = declared.get();
    String actual = HexFormat.of().formatHex(Blake2b.hash256(rawBytes));
    if (!expected.equalsIgnoreCase(actual)) {
      throw new GenesisHashMismatchException(
          "genesis hash mismatch for "
              + fileLabel
              + ": config.json declares "
              + hashKey
              + " "
              + expected
              + " but the file's Blake2b-256 is "
              + actual
              + " — refusing to follow a different genesis than the operator pinned");
    }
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
