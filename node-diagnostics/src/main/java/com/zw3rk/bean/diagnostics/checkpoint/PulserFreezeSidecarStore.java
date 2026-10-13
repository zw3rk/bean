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
   */
  static final int FORMAT_VERSION = 4;

  private static final int ARITY = 5;

  /** WS46 (b): the same fields, then the committee cold → hot keys at the point. */
  private static final int ARITY_WITH_COMMITTEE = 6;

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
   * governance's keys here, beside the freeze a TRUST resume already requires. Only present hot
   * keys are stored, as {@code GovernanceTracker} holds them.
   *
   * @param committeeHotKeys the keys at {@code point}, or {@code null} to store none
   */
  public static void write(
      Path dir, Point point, byte[] payload, Map<Credential, Optional<Credential>> committeeHotKeys)
      throws IOException {
    Objects.requireNonNull(dir, "dir");
    Objects.requireNonNull(point, "point");
    Objects.requireNonNull(payload, "payload");
    Files.createDirectories(dir);
    Path file = defaultPath(dir);
    Path tmp = Files.createTempFile(dir, FILE_NAME + ".", ".tmp");
    byte[] body = encodeBody(point, payload, committeeHotKeys);
    byte[] digest = sha256(body);
    byte[] out = new byte[body.length + digest.length];
    System.arraycopy(body, 0, out, 0, body.length);
    System.arraycopy(digest, 0, out, body.length, digest.length);
    try (java.nio.channels.FileChannel ch =
        java.nio.channels.FileChannel.open(tmp, java.nio.file.StandardOpenOption.WRITE)) {
      ch.write(java.nio.ByteBuffer.wrap(out));
      ch.force(true);
    }
    try {
      Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException atomicUnsupported) {
      Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
    }
    fsyncDirectory(dir);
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
    return loadDecoded(dir, expected).map(Decoded::committeeHotKeys);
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
      Map<Credential, Optional<Credential>> committeeHotKeys) {}

  /**
   * {@code [magic, version, slot, hash, payload]}, plus {@code [[cold, hot], ...]} sorted by cold
   * credential when keys are stored. A credential is {@code [isScript, hash]}.
   */
  private static byte[] encodeBody(
      Point point, byte[] payload, Map<Credential, Optional<Credential>> committeeHotKeys) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(committeeHotKeys == null ? ARITY : ARITY_WITH_COMMITTEE)
            .writeText(MAGIC)
            .writeUInt(FORMAT_VERSION)
            .writeInt(point.slotNo())
            .writeBytes(point.hash())
            .writeBytes(payload);
    if (committeeHotKeys != null) {
      List<Map.Entry<Credential, Credential>> pairs = new ArrayList<>();
      committeeHotKeys.forEach((cold, hot) -> hot.ifPresent(h -> pairs.add(Map.entry(cold, h))));
      pairs.sort(Map.Entry.comparingByKey(CRED_ORDER));
      w.writeArrayHeader(pairs.size());
      for (Map.Entry<Credential, Credential> e : pairs) {
        w.writeArrayHeader(2);
        writeCredential(w, e.getKey());
        writeCredential(w, e.getValue());
      }
    }
    return w.toByteArray();
  }

  private static Decoded decodeBody(byte[] body) {
    CborReader r = new CborReader(java.lang.foreign.MemorySegment.ofArray(body));
    long n = r.readArrayHeader();
    if (n != ARITY && n != ARITY_WITH_COMMITTEE) {
      throw new IllegalStateException("pulser sidecar arity " + n);
    }
    if (!MAGIC.equals(r.readTextString())) {
      throw new IllegalStateException("pulser sidecar magic");
    }
    if (r.readUInt() != FORMAT_VERSION) {
      throw new IllegalStateException("pulser sidecar version");
    }
    long slot = r.readInt();
    byte[] hash = CborSegments.bytes(r.readByteString());
    byte[] payload = CborSegments.bytes(r.readByteString());
    Map<Credential, Optional<Credential>> committee = null;
    if (n == ARITY_WITH_COMMITTEE) {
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
        if (committee.put(cold, Optional.of(readCredential(r))) != null) {
          throw new IllegalStateException("pulser sidecar committee duplicate cold key");
        }
      }
      committee = java.util.Collections.unmodifiableMap(committee);
    }
    if (r.hasRemaining()) {
      throw new IllegalStateException("pulser sidecar trailing bytes");
    }
    return new Decoded(slot, hash, payload, committee);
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
