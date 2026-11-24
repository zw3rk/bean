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
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.network.protocols.Point;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The pulser-freeze sidecar next to {@link LedgerCheckpointStore}. It is not the gov checkpoint
 * codec. The header carries the checkpoint's point. A file whose point does not match is ignored,
 * and TRUST resume falls back to the fresh fold. Beside the freeze it carries the committee cold →
 * hot keys at that point (WS46 (b)), which the gov checkpoint does not.
 *
 * <p>Load never throws. A missing, truncated, or hash-mismatched file is empty, and so is a file of
 * another format version.
 */
public final class PulserFreezeSidecarStore {

  public static final String FILE_NAME = "ledger-checkpoint.pulser";

  static final String MAGIC = "bean-pulser-freeze";

  /**
   * WS46 (c): 2 marks a sidecar written after WS39. Format 1 is refused, so TRUST does not resume
   * from it. Binaries before WS39 wrote format 1 with a freeze folded at major 9 and without the
   * enacted-deposit returns and prunes, and nothing else in the file tells those apart from a
   * correct one.
   *
   * <p>WS48: 3. Format 2 is refused too. Its committee hot keys were never pruned at an epoch
   * boundary (upstream {@code Conway/Rules/Epoch.hs:345-347}), so they can hold the key of a
   * removed member, and its freeze does not name the committee it seats, which a TRUST resume now
   * restores from it.
   *
   * <p>WS44 / WS57: 4. Format 3 is refused too. WS44 fixed an under-credited fee pot (the
   * collateral recorder skipped a block's fee return under a condition the checkpointed freeze's
   * treasury/fee accounting carries forward); a sidecar written by a pre-WS44 binary bakes the
   * under-credit into the freeze a TRUST resume restores. Production nodes upgrade from format-1
   * sidecars (already refused above), so this costs production no extra refold; it protects only a
   * dev/soak box that ran an intermediate integration build between WS48 and WS44.
   *
   * <p>NDC-B11: 5, an additive bump. Format 4 stored only the PRESENT committee hot keys, so the
   * {@code CommitteeMemberResigned} marker of a member that resigned was lost on every TRUST
   * resume, and a resigned member's re-authorisation would read as a first one (GOVCERT's {@code
   * ConwayCommitteeHasPreviouslyResigned} then never fires). Format 5 stores the marker too (a pair
   * whose hot credential is CBOR null) and a trailing flag that says whether the markers are
   * complete.
   *
   * <p>Both versions are read. A format 4 file is a good freeze with exact hot keys, so a TRUST
   * resume from it stays valid, but its committee carries no markers ({@link CommitteeKeys
   * #markersKnown} is false) and the node reads the committee as unknown until a fresh fold. A
   * format 4 reader meets a format 5 file as another version and refuses it, which costs one fresh
   * fold and is the safe direction.
   *
   * <p>TRUST-constitution: 6, an additive bump. The layout is format 5's; the version vouches that
   * the payload may carry the enacted constitution ({@code PulserFreezeSidecarCodec} arity 14: the
   * verbatim anchor bytes plus the {@code StrictMaybe} guardrails hash). A format 6 reader still
   * reads 4 and 5 — their payloads name no constitution, so the resume treats it as unknown and
   * falls back to the snapshot fold for it. A format 5 reader meets a format 6 file as another
   * version and refuses it, which costs one fresh fold and is the safe direction: an old binary
   * must never resume from a freeze whose constitution it cannot see.
   */
  static final int FORMAT_VERSION = 6;

  /** The last format that stored present hot keys only; still read, committee markers unknown. */
  static final int FORMAT_VERSION_NO_MARKERS = 4;

  /** The last format whose payload cannot carry a constitution; still read, constitution unknown. */
  static final int FORMAT_VERSION_NO_CONSTITUTION = 5;

  private static final int ARITY = 5;

  /** WS46 (b): the same fields, then the committee cold → hot keys at the point (format 4). */
  private static final int ARITY_WITH_COMMITTEE = 6;

  /** Format 5: the same fields, the committee pairs, then whether the markers are complete. */
  private static final int ARITY_WITH_COMMITTEE_MARKERS = 7;

  /**
   * The committee keys a sidecar stores. {@code keys} maps a cold credential to its hot credential
   * or to {@link Optional#empty()}, the resigned marker. {@code markersKnown} is false when the
   * keys are exact but a member that resigned is absent rather than marked (a format 4 file, or a
   * node that resumed from one).
   */
  public record CommitteeKeys(Map<Credential, Optional<Credential>> keys, boolean markersKnown) {
    public CommitteeKeys {
      keys = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(keys));
    }
  }

  /** Script flag first, then unsigned-lexicographic hash: the gov checkpoint codec's order. */
  private static final Comparator<Credential> CRED_ORDER =
      Comparator.comparing(Credential::isScript)
          .thenComparing(Credential::hash, Arrays::compareUnsigned);

  private static final int SHA256_LEN = 32;

  /** Largest sidecar load will read; a bigger file is empty (fresh fold), never read whole. */
  static final long MAX_FILE_BYTES = 1L << 30;

  private PulserFreezeSidecarStore() {}

  public static Path defaultPath(Path dbDir) {
    return dbDir.resolve(FILE_NAME);
  }

  /**
   * Write {@code payload} for {@code point}, atomically, without committee hot keys. A TRUST resume
   * refuses such a sidecar ({@link #loadCommitteeHotKeys} is empty). The payload is opaque to this
   * store.
   */
  public static void write(Path dir, Point point, byte[] payload) throws IOException {
    write(dir, point, payload, null);
  }

  /**
   * Write {@code payload} and the committee cold → hot keys at {@code point}, atomically. WS46 (b):
   * the gov checkpoint does not carry these keys, so the settled checkpointer stores its settled
   * governance's keys here, beside the freeze a TRUST resume already requires. NDC-B11: a resigned
   * member is stored as its marker ({@link Optional#empty()}), and the markers are declared
   * complete.
   *
   * @param committeeHotKeys the keys at {@code point}, or {@code null} to store none
   */
  public static void write(
      Path dir, Point point, byte[] payload, Map<Credential, Optional<Credential>> committeeHotKeys)
      throws IOException {
    write(dir, point, payload, committeeHotKeys, true);
  }

  /**
   * As above, with {@code markersKnown} false when the keys come from a tracker that resumed from a
   * format 4 sidecar and so lacks the markers of members that resigned before its checkpoint: the
   * next boot then reads the committee as unknown too. Ignored when no keys are stored.
   */
  public static void write(
      Path dir,
      Point point,
      byte[] payload,
      Map<Credential, Optional<Credential>> committeeHotKeys,
      boolean markersKnown)
      throws IOException {
    Objects.requireNonNull(dir, "dir");
    Objects.requireNonNull(point, "point");
    Objects.requireNonNull(payload, "payload");
    Files.createDirectories(dir);
    Path file = defaultPath(dir);
    Path tmp = Files.createTempFile(dir, FILE_NAME + ".", ".tmp");
    byte[] body = encodeBody(point, payload, committeeHotKeys, markersKnown);
    byte[] digest = sha256(body);
    byte[] out = new byte[body.length + digest.length];
    System.arraycopy(body, 0, out, 0, body.length);
    System.arraycopy(digest, 0, out, body.length, digest.length);
    try {
      try (java.nio.channels.FileChannel ch =
          java.nio.channels.FileChannel.open(tmp, java.nio.file.StandardOpenOption.WRITE)) {
        // STO38-1: a single write may transfer only part of the buffer — drain it fully before
        // forcing, or a short write publishes a truncated sidecar that fails strict resume.
        writeFully(ch, java.nio.ByteBuffer.wrap(out));
        ch.force(true);
      }
      try {
        Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (IOException atomicUnsupported) {
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
      }
    } catch (IOException | RuntimeException writeFails) {
      // STO38-1: a failed write/force/move must not leave an orphan .tmp behind.
      try {
        Files.deleteIfExists(tmp);
      } catch (IOException cleanupFails) {
        writeFails.addSuppressed(cleanupFails);
      }
      throw writeFails;
    }
    fsyncDirectory(dir);
  }

  /**
   * STO38-1: drain {@code buf} completely. A single {@code WritableByteChannel.write} may transfer
   * fewer bytes than remain (or none); publishing a partially written sidecar would replace a valid
   * one with a truncated file that fails strict resume on next boot. Package-visible for the
   * partial-channel test.
   */
  static void writeFully(java.nio.channels.WritableByteChannel ch, java.nio.ByteBuffer buf)
      throws IOException {
    while (buf.hasRemaining()) {
      int n = ch.write(buf);
      if (n <= 0) {
        throw new IOException("short write to PulserFreezeSidecarStore");
      }
    }
  }

  /**
   * The payload iff the file's point equals {@code expected}. Any other point, or any damage, is
   * empty.
   */
  public static Optional<byte[]> load(Path dir, Point expected) {
    return loadDecoded(dir, expected).map(Decoded::payload);
  }

  /**
   * The committee cold → hot keys stored with the payload, iff the file's point equals {@code
   * expected} and the file carries them. Empty otherwise: no file, another point, damage, or a
   * sidecar written without keys.
   */
  public static Optional<Map<Credential, Optional<Credential>>> loadCommitteeHotKeys(
      Path dir, Point expected) {
    return loadCommittee(dir, expected).map(CommitteeKeys::keys);
  }

  /**
   * As {@link #loadCommitteeHotKeys}, with whether the resigned markers are complete: true for a
   * format 5-or-later file written by a node that had them, false for a format 4 file (NDC-B11).
   */
  public static Optional<CommitteeKeys> loadCommittee(Path dir, Point expected) {
    return loadDecoded(dir, expected)
        .flatMap(
            d ->
                d.committeeHotKeys() == null
                    ? Optional.empty()
                    : Optional.of(new CommitteeKeys(d.committeeHotKeys(), d.markersKnown())));
  }

  private static Optional<Decoded> loadDecoded(Path dir, Point expected) {
    if (dir == null || expected == null) {
      return Optional.empty();
    }
    Path file = defaultPath(dir);
    try {
      // A symlink is refused, not followed: the sidecar must be the file this node wrote.
      if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
          || Files.size(file) > MAX_FILE_BYTES) {
        return Optional.empty();
      }
      byte[] bytes = Files.readAllBytes(file);
      if (bytes.length < SHA256_LEN) {
        return Optional.empty();
      }
      int bodyLen = bytes.length - SHA256_LEN;
      byte[] body = Arrays.copyOfRange(bytes, 0, bodyLen);
      byte[] trailer = Arrays.copyOfRange(bytes, bodyLen, bytes.length);
      if (!MessageDigest.isEqual(sha256(body), trailer)) {
        return Optional.empty();
      }
      Decoded decoded = decodeBody(body);
      if (decoded.slot() != expected.slotNo() || !Arrays.equals(decoded.hash(), expected.hash())) {
        return Optional.empty();
      }
      return Optional.of(decoded);
    } catch (IOException | RuntimeException | OutOfMemoryError ignored) {
      // Load never throws: an allocation failure on a huge file is a fresh fold, not a boot abort.
      return Optional.empty();
    }
  }

  /** {@code committeeHotKeys} is null when the sidecar carries none. */
  private record Decoded(
      long slot,
      byte[] hash,
      byte[] payload,
      Map<Credential, Optional<Credential>> committeeHotKeys,
      boolean markersKnown) {}

  /**
   * {@code [magic, version, slot, hash, payload]}, plus {@code [[cold, hot|null], ...]} sorted by
   * cold credential and a trailing {@code markersKnown} flag when keys are stored (formats 5 and 6;
   * a null hot credential is the resigned marker). A credential is {@code [isScript, hash]}.
   */
  private static byte[] encodeBody(
      Point point,
      byte[] payload,
      Map<Credential, Optional<Credential>> committeeHotKeys,
      boolean markersKnown) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(committeeHotKeys == null ? ARITY : ARITY_WITH_COMMITTEE_MARKERS)
            .writeText(MAGIC)
            .writeUInt(FORMAT_VERSION)
            .writeInt(point.slotNo())
            .writeBytes(point.hash())
            .writeBytes(payload);
    if (committeeHotKeys != null) {
      List<Map.Entry<Credential, Optional<Credential>>> pairs =
          new ArrayList<>(committeeHotKeys.entrySet());
      pairs.sort(Map.Entry.comparingByKey(CRED_ORDER));
      w.writeArrayHeader(pairs.size());
      for (Map.Entry<Credential, Optional<Credential>> e : pairs) {
        w.writeArrayHeader(2);
        writeCredential(w, e.getKey());
        if (e.getValue().isPresent()) {
          writeCredential(w, e.getValue().get());
        } else {
          w.writeNull(); // CommitteeMemberResigned
        }
      }
      w.writeBool(markersKnown);
    }
    return w.toByteArray();
  }

  private static Decoded decodeBody(byte[] body) {
    CborReader r = new CborReader(java.lang.foreign.MemorySegment.ofArray(body));
    long n = r.readArrayHeader();
    if (n != ARITY && n != ARITY_WITH_COMMITTEE && n != ARITY_WITH_COMMITTEE_MARKERS) {
      throw new IllegalStateException("pulser sidecar arity " + n);
    }
    if (!MAGIC.equals(r.readTextString())) {
      throw new IllegalStateException("pulser sidecar magic");
    }
    long version = r.readUInt();
    // The arity names the layout, the version vouches for it: format 4 is arity 5 or 6, formats 5
    // and 6 are arity 5 or 7. Anything else is another format and is refused.
    boolean v6 = version == FORMAT_VERSION;
    boolean v5 = version == FORMAT_VERSION_NO_CONSTITUTION;
    if (!v6 && !v5 && version != FORMAT_VERSION_NO_MARKERS) {
      throw new IllegalStateException("pulser sidecar version");
    }
    if ((v6 || v5) ? n == ARITY_WITH_COMMITTEE : n == ARITY_WITH_COMMITTEE_MARKERS) {
      throw new IllegalStateException("pulser sidecar arity " + n + " for version " + version);
    }
    long slot = r.readInt();
    byte[] hash = CborSegments.bytes(r.readByteString());
    byte[] payload = CborSegments.bytes(r.readByteString());
    Map<Credential, Optional<Credential>> committee = null;
    boolean markersKnown = false; // a format 4 file never stored a marker
    if (n == ARITY_WITH_COMMITTEE || n == ARITY_WITH_COMMITTEE_MARKERS) {
      long pairs = r.readArrayHeader();
      if (pairs < 0) {
        throw new IllegalStateException("pulser sidecar committee length");
      }
      committee = new LinkedHashMap<>();
      for (long i = 0; i < pairs; i++) {
        if (r.readArrayHeader() != 2) {
          throw new IllegalStateException("pulser sidecar committee pair");
        }
        Credential cold = readCredential(r);
        Optional<Credential> hot;
        // CBOR simple value: null, the resigned marker (formats 5 and 6 only).
        if ((v6 || v5) && r.peekMajorType() == 7) {
          r.readNull();
          hot = Optional.empty();
        } else {
          hot = Optional.of(readCredential(r));
        }
        if (committee.put(cold, hot) != null) {
          throw new IllegalStateException("pulser sidecar committee duplicate cold key");
        }
      }
      if (n == ARITY_WITH_COMMITTEE_MARKERS) {
        markersKnown = r.readBool();
      }
      committee = java.util.Collections.unmodifiableMap(committee);
    }
    if (r.hasRemaining()) {
      throw new IllegalStateException("pulser sidecar trailing bytes");
    }
    return new Decoded(slot, hash, payload, committee, markersKnown);
  }

  private static void writeCredential(CborWriter w, Credential c) {
    w.writeArrayHeader(2).writeBool(c.isScript()).writeBytes(c.hash());
  }

  private static Credential readCredential(CborReader r) {
    if (r.readArrayHeader() != 2) {
      throw new IllegalStateException("pulser sidecar credential");
    }
    boolean isScript = r.readBool();
    return new Credential(isScript, CborSegments.bytes(r.readByteString()));
  }

  private static byte[] sha256(byte[] data) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(data);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  private static void fsyncDirectory(Path dir) {
    try (java.nio.channels.FileChannel ch =
        java.nio.channels.FileChannel.open(dir, java.nio.file.StandardOpenOption.READ)) {
      ch.force(true);
    } catch (IOException ignored) {
      // Some filesystems refuse to open a directory for fsync.
    }
  }
}
