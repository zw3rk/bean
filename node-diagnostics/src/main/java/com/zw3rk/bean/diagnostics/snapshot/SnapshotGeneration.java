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
package com.zw3rk.bean.diagnostics.snapshot;

import com.zw3rk.bean.diagnostics.internal.BoundedFileReader;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Atomic, content-addressed publication of one snapshot raw-base generation. */
final class SnapshotGeneration {

  static final String CURRENT = "CURRENT";
  static final String GENERATIONS = "generations";
  static final String MANIFEST = "generation.manifest";
  static final String OVERLAY_IDENTITY = "utxo-overlay-generation";

  /**
   * Reader-semantics token for a {@code shelley-genesis.json}-seeded raw base — part of the cache
   * key, so it is what lets a reader change invalidate an already-published generation.
   *
   * <p>The rest of the key is (network id, base point, source digest). The source digest is a hash
   * of the genesis <b>bytes</b>: it detects a changed file, but it cannot detect a change in what
   * bean <em>reads out of</em> unchanged bytes. That gap is not hypothetical — before {@code
   * 1319f3eb2} the reader matched only the top-level {@code initialFunds}/{@code staking} layout
   * with no else-branch, so a genesis in cardano-ledger's {@code extraConfig} injection layout
   * (which is what upstream re-pinned magic 164 to) published a <b>0-entry</b> raw base with no
   * warning. A warm boot of the fixed bean re-derived the very same key from the very same bytes,
   * matched its own poisoned manifest, and reused it — the fixed reader never ran. Worse
   * asymmetrically: {@code GenesisStakeDistribution} re-parses on every boot and does read {@code
   * extraConfig}, so σ and reserves came out correct against an empty UTxO base.
   *
   * <p><b>BUMP THIS</b> (v2 → v3 → …) in the same commit as any change to which genesis layouts
   * {@code ShelleyGenesisInjection} (and any other reader behind {@code RawBaseFactory.fromGenesis})
   * accepts, or to how an accepted layout maps onto UTxO entries. A bump makes every previously
   * published genesis generation mismatch by construction, so it is rebuilt on the next boot; the
   * operational cost is one genesis re-seed, which is why this is a token and not the bean version
   * (a version would force a rebuild on every release).
   *
   * <p>{@code v2} = the {@code 1319f3eb2} reader: legacy top-level <i>or</i> {@code
   * extraConfig.<block>.data}, resolved per block, throwing on anything else.
   *
   * <p>{@code v3} = the WB-27 reader: every accepted initial-funds entry becomes a UTxO entry
   * (zero-coin stuffed outputs kept, as {@code registerInitialFunds} inserts them), prefixed with
   * the funded balances a sibling Byron genesis carries over the Byron→Shelley boundary.
   */
  static final String SOURCE_KIND_GENESIS = "shelley-genesis-v3";

  /**
   * Reader-semantics token for a Mithril-snapshot {@code tables}-seeded raw base. Bump this when
   * {@code RawUtxoBootstrap.fromTables} changes what it extracts from unchanged tables bytes, or a
   * warm boot reopens the old store and the fixed reader never runs.
   *
   * <p>{@code tables-v2} = tag-3 {@code DataHash32} is four little-endian words, re-emitted
   * big-endian. {@code tables} stored those bytes raw, so every tag-3 datum hash was byte-reversed
   * in groups of 8.
   */
  static final String SOURCE_KIND_TABLES = "tables-v2";

  private static final int MAGIC = 0x4253474e; // BSGN
  private static final int SCHEMA = 1;
  private static final int MAX_MANIFEST_BYTES = 4096;
  /** AD157: CURRENT / overlay-identity files hold one 64-hex id plus a newline; cap far above. */
  private static final int MAX_ID_FILE_BYTES = 256;

  private static final Pattern ID = Pattern.compile("[0-9a-f]{64}");
  private static final Pattern SELECTION_TEMPORARY =
      Pattern.compile(Pattern.quote(CURRENT) + "\\.[0-9]+\\.tmp");
  private static final HexFormat HEX = HexFormat.of();

  enum FaultPoint {
    AFTER_GENERATION_PUBLISH,
    AFTER_SELECTION_PUBLISH
  }

  record Opened(RawUtxoStore store, String identity, boolean reused) {}

  private record Source(int networkId, LedgerPoint basePoint, String kind, String digest) {}

  private record Manifest(
      int networkId,
      long baseSlot,
      byte[] baseHash,
      String sourceKind,
      String sourceDigest,
      long indexBytes,
      String indexDigest,
      long dataBytes,
      String dataDigest) {
    Manifest {
      baseHash = baseHash.clone();
    }

    @Override
    public byte[] baseHash() {
      return baseHash.clone();
    }

    boolean matches(Source source) {
      return networkId == source.networkId()
          && baseSlot == source.basePoint().slot()
          && java.util.Arrays.equals(baseHash, source.basePoint().hash())
          && sourceKind.equals(source.kind())
          && sourceDigest.equals(source.digest());
    }
  }

  private static final System.Logger LOG = System.getLogger(SnapshotGeneration.class.getName());

  private SnapshotGeneration() {}

  /**
   * @param auxiliaryFile an auxiliary source file whose bytes join the generation key (or {@code
   *     null} when the source has no auxiliary input): a change to it — or its appearance or
   *     disappearance — invalidates a published generation exactly like a change to {@code
   *     sourceFile}. The genesis branch passes the Byron sibling, so a Byron edit under unchanged
   *     Shelley bytes re-seeds instead of reusing a stale base. The auxiliary digest follows links
   *     (unlike {@link #digestFile}, which rejects a linked primary source); a dangling or
   *     unreadable auxiliary throws like any other source read.
   */
  static Opened openOrBuild(
      Path root,
      Path sourceFile,
      Path auxiliaryFile,
      String sourceKind,
      int networkId,
      LedgerPoint basePoint,
      SnapshotUtxoStores.RawBaseFactory factory,
      boolean tables,
      Consumer<FaultPoint> faults)
      throws IOException {
    requireConcreteBasePoint(basePoint);
    String sourceDigest = combinedSourceDigest(sourceFile, auxiliaryFile);
    Source source = new Source(networkId, basePoint, sourceKind, sourceDigest);
    Path generations = root.resolve(GENERATIONS);
    Files.createDirectories(generations);
    discardInterruptedBuilds(generations);

    String selected = readSelection(root);
    if (selected != null) {
      Path selectedDir = generations.resolve(selected);
      Manifest manifest = null;
      try {
        manifest = readAndVerifyGeneration(selectedDir, selected);
      } catch (IOException damaged) {
        // The raw base is a content-addressed cache derived from the source file: a deleted,
        // linked or corrupt selected generation is stale like a source mismatch, so rebuild a
        // verified one instead of failing the boot (ZD103). Nothing from the damaged directory is
        // used, and the rebuild publishes under a fresh identity.
        LOG.log(
            System.Logger.Level.WARNING,
            "raw UTxO base generation "
                + selected
                + " is damaged ("
                + damaged.getMessage()
                + "); rebuilding it from the source");
      }
      if (manifest != null && manifest.matches(source)) {
        Opened opened = new Opened(RawUtxoStore.open(selectedDir), selected, true);
        pruneSuperseded(generations, selected, generationsToKeep());
        return opened;
      }
    }

    Path staging = Files.createTempDirectory(generations, ".building-");
    try {
      RawUtxoStore built =
          tables
              ? factory.fromTables(sourceFile, networkId, staging)
              : factory.fromGenesis(sourceFile, staging);
      built.close();
      String sourceDigestAfterBuild = combinedSourceDigest(sourceFile, auxiliaryFile);
      if (!sourceDigest.equals(sourceDigestAfterBuild)) {
        throw new IOException("snapshot generation source changed while its raw pair was built");
      }
      Path index = staging.resolve("utxo.idx");
      Path data = staging.resolve("utxo.dat");
      Manifest manifest =
          new Manifest(
              networkId,
              basePoint.slot(),
              basePoint.hash(),
              sourceKind,
              sourceDigest,
              Files.size(index),
              digestFile(index),
              Files.size(data),
              digestFile(data));
      byte[] encoded = encode(manifest);
      String identity = HEX.formatHex(sha256().digest(encoded));
      Path manifestFile = staging.resolve(MANIFEST);
      Files.write(manifestFile, encoded, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
      forceFile(index);
      forceFile(data);
      forceFile(manifestFile);
      forceDirectory(staging);

      Path published = generations.resolve(identity);
      boolean reuse = false;
      if (Files.exists(published, LinkOption.NOFOLLOW_LINKS)) {
        try {
          readAndVerifyGeneration(published, identity);
          reuse = true;
        } catch (IOException damaged) {
          // The same content-addressed identity, but the published copy is damaged (ZD103): it is
          // the very generation a rebuild replaces. Drop it and publish the verified staging copy.
          deleteTree(published);
        }
      }
      if (reuse) {
        deleteTree(staging);
      } else {
        Files.move(staging, published, StandardCopyOption.ATOMIC_MOVE);
        forceDirectory(generations);
      }
      faults.accept(FaultPoint.AFTER_GENERATION_PUBLISH);
      writeSelection(root, identity);
      faults.accept(FaultPoint.AFTER_SELECTION_PUBLISH);
      discardLegacyPair(root);
      Opened opened = new Opened(RawUtxoStore.open(published), identity, false);
      pruneSuperseded(generations, identity, generationsToKeep());
      return opened;
    } finally {
      if (Files.exists(staging, LinkOption.NOFOLLOW_LINKS)) {
        deleteTree(staging);
      }
    }
  }

  /**
   * How many generations stay on disk, selected one included: {@code
   * -Dcardano.bean.snapshot.generations.keep=N}. The default 2 is CURRENT plus the previous
   * generation (ZD103 follow-up, owner 2026-11-10). A value below 1 disables the pruning (the
   * opt-out); to keep more, raise N.
   */
  static int generationsToKeep() {
    return Integer.getInteger("cardano.bean.snapshot.generations.keep", 2);
  }

  /**
   * Delete the generations beyond the newest {@code keep} (the selected one always counts and is
   * never deleted), logging each with its size. A generation is a rebuildable cache of the source
   * file, but every rebuild adds a multi-GB {@code utxo.dat}; unpruned they filled darwin-2. A
   * failure is logged and does not fail the boot: the cost is disk, not correctness.
   */
  static void pruneSuperseded(Path generations, String selected, int keep) {
    if (keep < 1) {
      return;
    }
    try {
      List<Path> others = new ArrayList<>();
      try (var children = Files.list(generations)) {
        for (Path child : children.toList()) {
          String name = child.getFileName().toString();
          if (ID.matcher(name).matches()
              && !name.equals(selected)
              && Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)
              && !Files.isSymbolicLink(child)) {
            others.add(child);
          }
        }
      }
      // Newest first by publication time (the manifest is written last, into the staging dir
      // that is then moved whole); ties break on the identity so the order is deterministic.
      others.sort(
          Comparator.comparingLong(SnapshotGeneration::publishedAt)
              .reversed()
              .thenComparing(p -> p.getFileName().toString()));
      for (int i = keep - 1; i < others.size(); i++) {
        Path old = others.get(i);
        long bytes = treeSize(old);
        deleteTree(old);
        LOG.log(
            System.Logger.Level.INFO,
            "deleted superseded raw UTxO base generation "
                + old.getFileName()
                + " ("
                + bytes
                + " bytes); keeping the selected one and "
                + (keep - 1)
                + " previous (-Dcardano.bean.snapshot.generations.keep="
                + keep
                + ")");
      }
    } catch (IOException | RuntimeException failed) {
      LOG.log(
          System.Logger.Level.WARNING,
          "could not prune superseded raw UTxO base generations: " + failed);
    }
  }

  private static long publishedAt(Path generation) {
    try {
      return Files.getLastModifiedTime(generation.resolve(MANIFEST)).toMillis();
    } catch (IOException unreadable) {
      return Long.MIN_VALUE; // an unreadable one is the first to go
    }
  }

  private static long treeSize(Path root) throws IOException {
    long total = 0;
    try (var paths = Files.walk(root)) {
      for (Path path : paths.toList()) {
        if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
          total += Files.size(path);
        }
      }
    }
    return total;
  }

  static void writeOverlayIdentity(Path dbDir, String identity) throws IOException {
    writeAtomicText(dbDir, OVERLAY_IDENTITY, identity + "\n");
  }

  static boolean overlayIdentityMatches(Path dbDir, String identity) throws IOException {
    Path file = dbDir.resolve(OVERLAY_IDENTITY);
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
      return false;
    }
    try {
      return readIdFile(file, "overlay identity").equals(identity);
    } catch (IOException oversized) {
      return false; // AD157: an oversized identity file cannot match; rebuilt as for a mismatch
    }
  }

  static void removeCheckpoint(Path dbDir, Path checkpoint) throws IOException {
    if (Files.deleteIfExists(checkpoint)) {
      forceDirectory(dbDir);
    }
  }

  /** Remove only regular temporaries left by an interrupted atomic {@code CURRENT} write. */
  static void discardInterruptedSelectionWrites(Path root) throws IOException {
    List<Path> interrupted = new ArrayList<>();
    try (var entries = Files.list(root)) {
      var iterator = entries.iterator();
      while (iterator.hasNext()) {
        Path entry = iterator.next();
        if (!SELECTION_TEMPORARY.matcher(entry.getFileName().toString()).matches()) {
          continue;
        }
        if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(entry)) {
          throw new IllegalArgumentException(
              "raw UTxO base cache contains an unsafe selection temporary: " + entry);
        }
        interrupted.add(entry);
      }
    }
    for (Path entry : interrupted) {
      if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(entry)) {
        throw new IllegalArgumentException(
            "raw UTxO base cache contains an unsafe selection temporary: " + entry);
      }
      Files.delete(entry);
    }
    if (!interrupted.isEmpty()) {
      forceDirectory(root);
    }
  }

  private static Manifest readAndVerifyGeneration(Path directory, String expectedIdentity)
      throws IOException {
    if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
        || Files.isSymbolicLink(directory)) {
      throw new IOException("snapshot generation is linked or missing: " + directory);
    }
    List<String> expected = List.of(MANIFEST, "utxo.dat", "utxo.idx");
    try (var children = Files.list(directory)) {
      for (Path child : children.toList()) {
        if (!expected.contains(child.getFileName().toString())
            || !Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)
            || Files.isSymbolicLink(child)) {
          throw new IOException("unsafe snapshot generation entry: " + child);
        }
      }
    }
    byte[] encoded =
        BoundedFileReader.read(directory.resolve(MANIFEST), MAX_MANIFEST_BYTES, MANIFEST);
    String actualIdentity = HEX.formatHex(sha256().digest(encoded));
    if (!actualIdentity.equals(expectedIdentity)) {
      throw new IOException(
          "snapshot generation identity mismatch: expected "
              + expectedIdentity
              + " but manifest is "
              + actualIdentity);
    }
    Manifest manifest = decode(encoded);
    requireFileIdentity(
        directory.resolve("utxo.idx"), manifest.indexBytes(), manifest.indexDigest());
    requireFileIdentity(directory.resolve("utxo.dat"), manifest.dataBytes(), manifest.dataDigest());
    return manifest;
  }

  private static void requireFileIdentity(Path file, long expectedBytes, String expectedDigest)
      throws IOException {
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
        || Files.isSymbolicLink(file)
        || Files.size(file) != expectedBytes) {
      throw new IOException("snapshot generation raw file identity mismatch: " + file);
    }
    String actual = digestFile(file);
    if (!actual.equals(expectedDigest)) {
      throw new IOException(
          "snapshot generation raw file digest mismatch: "
              + file
              + " expected="
              + expectedDigest
              + " actual="
              + actual);
    }
  }

  private static byte[] encode(Manifest manifest) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(bytes)) {
      out.writeInt(MAGIC);
      out.writeInt(SCHEMA);
      out.writeInt(manifest.networkId());
      out.writeLong(manifest.baseSlot());
      out.writeInt(manifest.baseHash().length);
      out.write(manifest.baseHash());
      out.writeUTF(manifest.sourceKind());
      out.writeUTF(manifest.sourceDigest());
      out.writeLong(manifest.indexBytes());
      out.writeUTF(manifest.indexDigest());
      out.writeLong(manifest.dataBytes());
      out.writeUTF(manifest.dataDigest());
    }
    return bytes.toByteArray();
  }

  private static Manifest decode(byte[] encoded) throws IOException {
    try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(encoded))) {
      if (in.readInt() != MAGIC || in.readInt() != SCHEMA) {
        throw new IOException("unsupported snapshot generation manifest");
      }
      int networkId = in.readInt();
      long baseSlot = in.readLong();
      int hashLength = in.readInt();
      if (hashLength != 32) {
        throw new IOException("snapshot generation base hash must be 32 bytes");
      }
      byte[] baseHash = in.readNBytes(hashLength);
      String sourceKind = in.readUTF();
      String sourceDigest = requireDigest(in.readUTF());
      long indexBytes = in.readLong();
      String indexDigest = requireDigest(in.readUTF());
      long dataBytes = in.readLong();
      String dataDigest = requireDigest(in.readUTF());
      if (baseSlot < 0 || indexBytes < 0 || dataBytes < 0 || in.available() != 0) {
        throw new IOException("invalid snapshot generation manifest values");
      }
      return new Manifest(
          networkId,
          baseSlot,
          baseHash,
          sourceKind,
          sourceDigest,
          indexBytes,
          indexDigest,
          dataBytes,
          dataDigest);
    }
  }

  private static String requireDigest(String digest) throws IOException {
    if (!ID.matcher(digest).matches()) {
      throw new IOException("invalid SHA-256 identity in snapshot generation manifest");
    }
    return digest;
  }

  private static void requireConcreteBasePoint(LedgerPoint basePoint) {
    if (basePoint == null
        || basePoint.slot() < 0
        || basePoint.hash() == null
        || basePoint.hash().length != 32) {
      throw new IllegalArgumentException(
          "snapshot generation requires a concrete 32-byte base point");
    }
  }

  /** AD157: bounded read of a small id file; an oversized file is an IOException, never an OOM. */
  private static String readIdFile(Path file, String description) throws IOException {
    try {
      return new String(
              BoundedFileReader.read(file, MAX_ID_FILE_BYTES, description),
              java.nio.charset.StandardCharsets.UTF_8)
          .trim();
    } catch (IllegalArgumentException oversized) {
      throw new IOException(description + " is oversized or not a regular file: " + file, oversized);
    }
  }

  private static String readSelection(Path root) throws IOException {
    Path current = root.resolve(CURRENT);
    if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
      return null;
    }
    if (!Files.isRegularFile(current, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(current)) {
      throw new IOException("snapshot generation selection is linked or non-regular: " + current);
    }
    String identity = readIdFile(current, "snapshot generation selection");
    if (!ID.matcher(identity).matches()) {
      throw new IOException("invalid snapshot generation selection: " + identity);
    }
    return identity;
  }

  private static void writeSelection(Path root, String identity) throws IOException {
    writeAtomicText(root, CURRENT, identity + "\n");
  }

  private static void writeAtomicText(Path directory, String name, String content)
      throws IOException {
    Files.createDirectories(directory);
    Path temporary = Files.createTempFile(directory, name + ".", ".tmp");
    try {
      Files.writeString(temporary, content, StandardOpenOption.TRUNCATE_EXISTING);
      forceFile(temporary);
      Files.move(
          temporary,
          directory.resolve(name),
          StandardCopyOption.ATOMIC_MOVE,
          StandardCopyOption.REPLACE_EXISTING);
      forceDirectory(directory);
    } finally {
      Files.deleteIfExists(temporary);
    }
  }

  /**
   * The source digest over the primary file and the auxiliary file: the SHA-256 (hex, so the
   * manifest's digest gate accepts it) of {@code "<primary-hex>|<aux-hex>"} — or {@code
   * "<primary-hex>|absent"} when there is no auxiliary file. A Byron edit (or its appearance or
   * disappearance) under unchanged Shelley bytes changes this digest and re-seeds.
   */
  private static String combinedSourceDigest(Path sourceFile, Path auxiliaryFile)
      throws IOException {
    if (auxiliaryFile == null) {
      // No auxiliary input: the key is exactly the primary digest, so generations published
      // before the auxiliary key existed (e.g. every Mithril-tables base) still match.
      return digestFile(sourceFile);
    }
    String joined = digestFile(sourceFile) + "|" + digestAuxiliary(auxiliaryFile);
    return HEX.formatHex(sha256().digest(joined.getBytes(StandardCharsets.UTF_8)));
  }

  /**
   * The auxiliary digest: {@code "absent"} when there is no auxiliary file, else the SHA-256 of
   * its bytes, links followed. A dangling or unreadable auxiliary throws — it is a source read
   * like any other, and a silently re-seeded-without-it base would be the stale-generation bug
   * the key exists to prevent.
   */
  private static String digestAuxiliary(Path auxiliaryFile) throws IOException {
    if (auxiliaryFile == null) {
      return "absent";
    }
    MessageDigest digest = sha256();
    byte[] buffer = new byte[64 * 1024];
    try (InputStream input = Files.newInputStream(auxiliaryFile)) {
      int read;
      while ((read = input.read(buffer)) >= 0) {
        digest.update(buffer, 0, read);
      }
    }
    return HEX.formatHex(digest.digest());
  }

  private static String digestFile(Path file) throws IOException {
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file)) {
      throw new IOException("snapshot generation source is linked or non-regular: " + file);
    }
    MessageDigest digest = sha256();
    byte[] buffer = new byte[64 * 1024];
    try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
      int read;
      while ((read = input.read(buffer)) >= 0) {
        digest.update(buffer, 0, read);
      }
    }
    return HEX.formatHex(digest.digest());
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable", impossible);
    }
  }

  private static void forceFile(Path file) throws IOException {
    try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
      channel.force(true);
    }
  }

  private static void forceDirectory(Path directory) throws IOException {
    try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
      channel.force(true);
    }
  }

  private static void discardInterruptedBuilds(Path generations) throws IOException {
    try (var children = Files.list(generations)) {
      for (Path child : children.toList()) {
        String name = child.getFileName().toString();
        if (name.startsWith(".building-") && Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
          deleteTree(child);
        } else if (!ID.matcher(name).matches()
            || !Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)
            || Files.isSymbolicLink(child)) {
          throw new IOException("unsafe snapshot generation directory entry: " + child);
        }
      }
    }
  }

  private static void discardLegacyPair(Path root) throws IOException {
    Files.deleteIfExists(root.resolve("utxo.idx"));
    Files.deleteIfExists(root.resolve("utxo.dat"));
    forceDirectory(root);
  }

  private static void deleteTree(Path root) throws IOException {
    try (var paths = Files.walk(root)) {
      for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
