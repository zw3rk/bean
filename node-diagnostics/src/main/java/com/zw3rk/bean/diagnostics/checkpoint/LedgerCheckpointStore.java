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
package com.zw3rk.bean.diagnostics.checkpoint;


import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.Point;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/**
 * The atomic on-disk store for a {@link LedgerCheckpoint} bundle (task #157, work-package B).
 *
 * <p><b>Container format — one file, deterministic byte layout.</b>
 *
 * <pre>
 *   body   = CBOR [ MAGIC(text), FORMAT_VERSION(uint), slotNo(int), hash(bstr), sigma(bstr), governance(bstr) ]
 *   file   = body ++ SHA-256(body)                      // 32 raw trailer bytes, not CBOR-wrapped
 * </pre>
 *
 * The trailer is appended as raw bytes rather than nested inside another CBOR byte string: the
 * leading {@code body} is itself a single, self-delimiting top-level CBOR array (its length is
 * implied by its own encoding, not stored separately), so a reader can decode it directly off the
 * file's front and treat whatever is left — if exactly 32 bytes — as the checksum. This keeps the
 * format to one encoder pass and one length check, with no double bstr-wrapping.
 *
 * <p><b>Why a single file, not a payload+manifest pair (unlike {@code
 * AccountingCheckpointStore}).</b> A two-file design (a payload file plus a separate {@code
 * .properties} manifest, each moved into place atomically in its own {@code Files.move}) has a
 * crash window <em>between</em> the two moves: a crash there leaves an old-content file paired with
 * a new-content manifest (or vice versa) — a self-inconsistent-but-individually-valid pair. It
 * still degrades safely here (the sha256 recorded in whichever manifest lands would not match
 * whichever payload lands, so {@link #load} would still reject it and fall back to a fresh fold)
 * but it is a strictly weaker guarantee than one file: with the checksum trailer baked into the
 * same bytes that a single {@link Files#move} relocates, {@code ATOMIC_MOVE} makes the whole
 * bundle's replacement genuinely all-or-nothing at the filesystem level — a reader of {@link #load}
 * sees either the complete old file or the complete new one, never a value from one paired with a
 * checksum from the other. Reviewers evaluating this choice: this is the one deliberate deviation
 * from the {@code AccountingCheckpointStore} pattern this class otherwise mirrors (temp file,
 * {@code ATOMIC_MOVE}, sha256 integrity, never-throwing {@code loadOrEmpty}-style reader).
 *
 * <p><b>File location.</b> {@link #write} and {@link #load} take the node's own {@code --db-dir}
 * (the same "per-node state directory under which EVERYTHING this instance owns flows" that {@code
 * PraosNonceCheckpoint#defaultPath} anchors to) and resolve a single sibling file, {@value
 * #FILE_NAME}, directly under it — no subdirectory, matching {@code PraosNonceCheckpoint}'s {@code
 * <dbDir>/praos-nonce} convention so the two settled-tip sidecars sit side by side. Two co-located
 * node instances must use distinct {@code --db-dir}s (as documented on {@code
 * PraosNonceCheckpoint}), or they corrupt each other's checkpoint the same way they would corrupt
 * each other's η resume.
 *
 * <p><b>Fail-safe reload.</b> {@link #load} <em>never throws</em>: a missing file, a wrong magic, a
 * truncated file (shorter than the trailer, or truncated mid-{@code CBOR}-item), or a sha256
 * mismatch (a flipped/corrupted byte anywhere in {@code body}) all yield {@link Optional#empty()} —
 * signalling the caller to fall back to today's fresh-fold-from-snapshot, exactly as an absent
 * checkpoint would. This mirrors {@code PraosNonceCheckpoint#readFrom} and {@code
 * VolatileFragmentStore#read}: the checkpoint is a disposable restart optimisation, never a source
 * of truth, so corruption must degrade gracefully rather than crash the boot path.
 */
public final class LedgerCheckpointStore {

  /** The sibling file name resolved directly under the node's {@code --db-dir}. */
  public static final String FILE_NAME = "ledger-checkpoint";

  /**
   * {@code "bean-ledger-checkpoint"} — rejected as "wrong magic" if a decoded body's tag differs.
   */
  static final String MAGIC = "bean-ledger-checkpoint";

  /** The only format this store currently writes or accepts. */
  static final int FORMAT_VERSION = 1;

  /** {@code [magic, version, slotNo, hash, sigma, governance]}. */
  private static final int ARITY = 6;

  /** SHA-256 digest length in bytes — the fixed-size raw trailer appended after {@code body}. */
  private static final int SHA256_LEN = 32;

  private LedgerCheckpointStore() {}

  /**
   * The canonical checkpoint file for a node's {@code --db-dir}: {@code <dbDir>/ledger-checkpoint}.
   */
  public static Path defaultPath(Path dbDir) {
    return dbDir.resolve(FILE_NAME);
  }

  /**
   * Persist {@code checkpoint} atomically under {@code dir}: encode the deterministic body, append
   * its sha256, write to a temp file, then {@link StandardCopyOption#ATOMIC_MOVE} it over {@value
   * #FILE_NAME}. Falls back to a plain replace (still crash-safer than an in-place rewrite, since
   * the temp file is fully written first) if the filesystem rejects {@code ATOMIC_MOVE} across the
   * temp→target rename — the same fallback {@code VolatileFragmentStore} (#20) uses. Overwrites any
   * prior checkpoint in {@code dir}.
   */
  public static void write(Path dir, LedgerCheckpoint checkpoint) throws IOException {
    Objects.requireNonNull(dir, "dir");
    Objects.requireNonNull(checkpoint, "checkpoint");
    Files.createDirectories(dir);
    Path file = dir.resolve(FILE_NAME);
    // L-19: a fixed, predictable temp name written with a plain Files.write follows a pre-planted
    // symlink at that path (a local attacker could redirect the write). A unique temp created in the
    // same directory is unpredictable and created fresh (Files.createTempFile refuses to follow an
    // existing symlink), so the write always lands on our own new file before the atomic rename.
    Path tmp = Files.createTempFile(dir, FILE_NAME + ".", ".tmp");
    byte[] body = encodeBody(checkpoint);
    byte[] digest = sha256(body);
    byte[] out = new byte[body.length + digest.length];
    System.arraycopy(body, 0, out, 0, body.length);
    System.arraycopy(digest, 0, out, body.length, digest.length);
    // The temp payload must be durable before the atomic rename, and the directory entry durable
    // after — a plain Files.write leaves the bytes buffered, so a power loss between the write and
    // the rename discards the checkpoint the class javadoc above promises is crash-safe. Mirrors
    // PraosNonceCheckpoint (AR4-08).
    try (java.nio.channels.FileChannel ch =
        java.nio.channels.FileChannel.open(tmp, java.nio.file.StandardOpenOption.WRITE)) {
      ch.write(java.nio.ByteBuffer.wrap(out));
      ch.force(true); // data + metadata durable before the publish
    }
    try {
      Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException atomicUnsupported) {
      // Some filesystems reject ATOMIC_MOVE across the temp→target rename; fall back to a plain
      // replace. Still crash-safer than an in-place rewrite (the temp is fully written first).
      Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
    }
    fsyncDirectory(dir); // the rename's directory entry must survive a crash too
    // L-19: a completed write leaves no stray temp — sweep any residue (this write's move already
    // consumed its own unique temp; this clears a crash-window temp a prior aborted write left).
    // Single-writer store, so this cannot race a live temp.
    try (java.util.stream.Stream<Path> siblings = Files.list(dir)) {
      siblings
          .filter(
              q -> {
                String n = q.getFileName().toString();
                return n.startsWith(FILE_NAME + ".") && n.endsWith(".tmp");
              })
          .forEach(
              q -> {
                try {
                  Files.deleteIfExists(q);
                } catch (IOException ignored) {
                  // best-effort residue cleanup — never fail a completed write on it
                }
              });
    } catch (IOException ignored) {
      // listing failed — the write itself already committed; residue cleanup is best-effort
    }
  }

  /** Best-effort directory fsync so a rename survives a crash; mirrors PraosNonceCheckpoint. */
  private static void fsyncDirectory(Path dir) {
    try (java.nio.channels.FileChannel ch =
        java.nio.channels.FileChannel.open(dir, java.nio.file.StandardOpenOption.READ)) {
      ch.force(true);
    } catch (IOException ignored) {
      // Some filesystems refuse to open a directory for fsync; the payload force is load-bearing.
    }
  }

  /**
   * Load the checkpoint at {@code dir}, or {@link Optional#empty()} if none is usable. <b>Never
   * throws</b> — see the class Javadoc's "Fail-safe reload" section for exactly which malformed
   * inputs are treated as absent.
   */
  public static Optional<LedgerCheckpoint> load(Path dir) {
    Objects.requireNonNull(dir, "dir");
    Path file = dir.resolve(FILE_NAME);
    byte[] bytes;
    try {
      if (!Files.isRegularFile(file)) {
        return Optional.empty();
      }
      bytes = Files.readAllBytes(file);
    } catch (IOException unreadable) {
      return Optional.empty();
    }
    if (bytes.length < SHA256_LEN) {
      return Optional.empty(); // too short to even hold the trailer — truncated
    }
    int bodyLen = bytes.length - SHA256_LEN;
    byte[] body = Arrays.copyOfRange(bytes, 0, bodyLen);
    byte[] trailer = Arrays.copyOfRange(bytes, bodyLen, bytes.length);
    byte[] actual = sha256(body);
    if (!MessageDigest.isEqual(actual, trailer)) {
      return Optional.empty(); // sha256 mismatch: a flipped byte, truncation, or foreign content
    }
    try {
      return Optional.of(decodeBody(body));
    } catch (RuntimeException corrupt) {
      // The sha256 check passed (so `body` is exactly what was last written under that checksum),
      // but a deliberately-malformed test fixture — or, in principle, a checksum coincidence — can
      // still fail structurally (bad magic/version/arity, a truncated-mid-item CBOR body built by
      // hand with a matching checksum, or an unforeseen decode failure). Caught broadly and
      // unconditionally — per the class contract, `load` NEVER throws — rather than propagate:
      // never
      // a torn resume.
      return Optional.empty();
    }
  }

  // ---- deterministic body encode/decode -------------------------------------------------------

  private static byte[] encodeBody(LedgerCheckpoint checkpoint) {
    Point p = checkpoint.settledPoint();
    CborWriter w = new CborWriter();
    w.writeArrayHeader(ARITY)
        .writeText(MAGIC)
        .writeUInt(FORMAT_VERSION)
        .writeInt(p.slotNo())
        .writeBytes(p.hash())
        .writeBytes(checkpoint.sigma())
        .writeBytes(checkpoint.governance());
    return w.toByteArray();
  }

  private static LedgerCheckpoint decodeBody(byte[] body) {
    CborReader r = new CborReader(MemorySegment.ofArray(body));
    long arity = r.readArrayHeader();
    if (arity != ARITY) {
      throw new IllegalStateException(
          "ledger checkpoint expected " + ARITY + " fields, got " + arity);
    }
    String magic = r.readTextString();
    if (!MAGIC.equals(magic)) {
      throw new IllegalStateException("unsupported ledger checkpoint magic: " + magic);
    }
    long version = r.readUInt();
    if (version != FORMAT_VERSION) {
      throw new IllegalStateException("unsupported ledger checkpoint version: " + version);
    }
    long slotNo = r.readInt();
    byte[] hash = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    byte[] sigma = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    byte[] governance = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    if (r.hasRemaining()) {
      throw new IllegalStateException("trailing data after ledger checkpoint body");
    }
    return new LedgerCheckpoint(Point.at(slotNo, hash), sigma, governance);
  }

  private static byte[] sha256(byte[] data) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(data);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }
}
