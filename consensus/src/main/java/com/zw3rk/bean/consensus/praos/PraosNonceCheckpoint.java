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
package com.zw3rk.bean.consensus.praos;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The persisted Praos nonce state at a <b>settled</b> chain point — the #78 fix. bean's per-peer
 * header validators seed at the bootstrap snapshot's {@link PraosNonces} and evolve η
 * block-by-block. On a resume/restart a fresh validator otherwise re-derives η by fast-forwarding
 * the retained header chain from the snapshot seed. That re-derivation is only correct when the
 * retained chain is <em>contiguous</em> with the snapshot: when its earliest block sits above the
 * snapshot, the fast-forward silently skips the gap's blocks, evolves a wrong η, and
 * VRF-false-rejects the canonical next block.
 *
 * <p>Checkpointing the settled-tip {@link PraosNonces} (with its epoch and the CONS-5 op-cert
 * counters, keyed by the settled point) decouples the resume η from the snapshot: a resume seeds
 * the validators at the checkpoint's <em>actual</em> η — no multi-epoch re-derivation, and no
 * dependence on the retained chain reaching all the way back to the snapshot. Node-runtime wiring
 * writes it as the settled frontier advances and reads it on resume.
 *
 * <p>Binary sidecar format (big-endian, atomic temp+rename), sibling to the chain store — magic
 * {@code "BNP3"}, then the point (slot + hash), epoch, the six nonces (each length-prefixed; empty
 * = {@link Nonce#NEUTRAL}; the sixth is {@code previousEpochNonce}, cert-validation-only state),
 * the op-cert counters (sorted for a deterministic file), and a BLAKE2b-256 integrity digest over
 * every preceding byte. Legacy BNP2 files (five nonces, no previous-epoch nonce) still parse —
 * the missing nonce resumes as {@link Nonce#NEUTRAL} — while BNP1 had no integrity digest and is
 * rejected fail-closed.
 *
 * @param slot the settled point's absolute slot — the tip this state is valid at
 * @param hash the settled point's block hash (a resume positions a caught-up peer here)
 * @param epoch the epoch {@code slot} falls in (the validator's {@code currentEpoch} at this point)
 * @param nonces the full Praos nonce tuple evolved through the block at {@code (slot, hash)}
 * @param opcertCounters per-issuer (hex pool id) last op-cert counter in force at this point
 */
public record PraosNonceCheckpoint(
    long slot, byte[] hash, long epoch, PraosNonces nonces, Map<String, Long> opcertCounters) {

  private static final int MAGIC = 0x424E5033; // "BNP3" — writes include previousEpochNonce
  private static final int MAGIC_BNP2 = 0x424E5032; // "BNP2" — legacy five-nonce checkpoint
  private static final int HASH_LEN = 32;
  private static final int NONCE_LEN = 32;
  private static final int DIGEST_LEN = 32;
  private static final int ISSUER_HEX_LEN = 56;
  private static final int MIN_FILE_BYTES = 112;
  static final int MAX_FILE_BYTES = 1_400_000;
  static final int MAX_OPCERT_COUNTERS = 20_000;

  /** Defensive copies: the record shares no mutable array/map with its caller. */
  public PraosNonceCheckpoint {
    if (slot < 0) {
      throw new IllegalArgumentException("checkpoint slot must be nonnegative: " + slot);
    }
    if (epoch < 0) {
      throw new IllegalArgumentException("checkpoint epoch must be nonnegative: " + epoch);
    }
    Objects.requireNonNull(hash, "hash");
    if (hash.length != HASH_LEN) {
      throw new IllegalArgumentException(
          "checkpoint hash must be exactly " + HASH_LEN + " bytes, got " + hash.length);
    }
    Objects.requireNonNull(nonces, "nonces");
    validateNonce("epoch", nonces.epoch());
    validateNonce("evolving", nonces.evolving());
    validateNonce("candidate", nonces.candidate());
    validateNonce("lab", nonces.lab());
    validateNonce("lastEpochBlock", nonces.lastEpochBlock());
    validateNonce("previousEpochNonce", nonces.previousEpochNonce());
    Objects.requireNonNull(opcertCounters, "opcertCounters");
    if (opcertCounters.size() > MAX_OPCERT_COUNTERS) {
      throw new IllegalArgumentException(
          "too many op-cert counters: " + opcertCounters.size() + " > " + MAX_OPCERT_COUNTERS);
    }
    for (Map.Entry<String, Long> entry : opcertCounters.entrySet()) {
      String issuer = Objects.requireNonNull(entry.getKey(), "op-cert issuer");
      Long counter = Objects.requireNonNull(entry.getValue(), "op-cert counter");
      if (!isValidIssuer(issuer)) {
        throw new IllegalArgumentException(
            "op-cert issuer must be a lowercase 28-byte hex pool id: " + issuer);
      }
      if (counter < 0) {
        throw new IllegalArgumentException(
            "op-cert counter for " + issuer + " must be nonnegative: " + counter);
      }
    }
    hash = hash.clone();
    opcertCounters = Map.copyOf(opcertCounters);
  }

  /** The checkpoint point's hash (a fresh copy; callers must not mutate the returned array). */
  @Override
  public byte[] hash() {
    return hash.clone();
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof PraosNonceCheckpoint checkpoint
        && slot == checkpoint.slot
        && epoch == checkpoint.epoch
        && Arrays.equals(hash, checkpoint.hash)
        && nonces.equals(checkpoint.nonces)
        && opcertCounters.equals(checkpoint.opcertCounters);
  }

  @Override
  public int hashCode() {
    int result = Objects.hash(slot, epoch, nonces, opcertCounters);
    return 31 * result + Arrays.hashCode(hash);
  }

  /**
   * The canonical checkpoint file for a node's state directory: {@code <dbDir>/praos-nonce}.
   * Callers MUST derive the path from the instance's state directory, never from a shared network
   * default: two co-located instances on the same network but different state directories would
   * otherwise share one checkpoint and corrupt each other's η resume.
   */
  public static Path defaultPath(Path dbDir) {
    return dbDir.resolve("praos-nonce");
  }

  /**
   * Persist atomically (temp file + {@code ATOMIC_MOVE}) so a crash mid-write never truncates it.
   */
  public void writeTo(Path file) {
    Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
    try {
      if (file.getParent() != null) {
        Files.createDirectories(file.getParent());
      }
      byte[] payload = encodePayload();
      byte[] digest = Blake2b.hash256(payload);
      // AR4-08: the temp file must be DURABLE before the atomic rename, and the directory entry
      // durable after — otherwise a power loss between the (buffered, un-fsynced) write and the
      // rename leaves an absent-or-torn sidecar, which readForResume treats as "no checkpoint" and
      // silently falls back to the snapshot seed: the exact stale-η resume hazard the strict reader
      // exists to catch (#78 family). Mirrors EbTxStore/ImmutableDb: force the file, then fsync the
      // parent dir after the rename.
      try (FileChannel ch =
          FileChannel.open(
              tmp,
              StandardOpenOption.CREATE,
              StandardOpenOption.WRITE,
              StandardOpenOption.TRUNCATE_EXISTING)) {
        writeFully(ch, java.nio.ByteBuffer.wrap(payload));
        writeFully(ch, java.nio.ByteBuffer.wrap(digest));
        ch.force(true); // data + metadata durable before the publish
      }
      Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      forceDirectory(file.toAbsolutePath().getParent());
    } catch (IOException e) {
      throw new UncheckedIOException("writing Praos nonce checkpoint to " + file + " failed", e);
    }
  }

  /**
   * SEC-D-4: fsync {@code directory} so the checkpoint rename's directory entry survives a crash
   * too. A {@code force(true)} failure propagates: silently swallowing it would declare a
   * checkpoint durable that a power loss can still tear away. Only opening the directory is
   * best-effort (some filesystems refuse to open a directory at all), mirroring {@code
   * EbTxStore}/{@code ImmutableDb}.
   */
  static void forceDirectory(Path directory) throws IOException {
    if (directory == null) {
      return;
    }
    final FileChannel opened;
    try {
      opened = FileChannel.open(directory, StandardOpenOption.READ);
    } catch (IOException | RuntimeException unsupported) {
      return; // opening a directory for fsync is unsupported here; the file force above stands
    }
    try (FileChannel dirChannel = opened) {
      forceChannel(dirChannel);
    }
  }

  /** SEC-D-4: the fsync itself — any failure reaches the caller. */
  static void forceChannel(FileChannel channel) throws IOException {
    channel.force(true);
  }

  /**
   * NONCE31-1: drain {@code buf} completely. A single {@code FileChannel.write} may transfer fewer
   * bytes than remain (or none); publishing a partially written checkpoint would replace a valid
   * one with a truncated file that fails strict resume on next boot.
   */
  static void writeFully(java.nio.channels.WritableByteChannel ch, java.nio.ByteBuffer buf)
      throws IOException {
    while (buf.hasRemaining()) {
      int n = ch.write(buf);
      if (n <= 0) {
        throw new IOException("short write to PraosNonceCheckpoint");
      }
    }
  }

  private byte[] encodePayload() throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(bytes)) {
      out.writeInt(MAGIC);
      out.writeLong(slot);
      out.writeInt(hash.length);
      out.write(hash);
      out.writeLong(epoch);
      writeNonce(out, nonces.epoch());
      writeNonce(out, nonces.evolving());
      writeNonce(out, nonces.candidate());
      writeNonce(out, nonces.lab());
      writeNonce(out, nonces.lastEpochBlock());
      writeNonce(out, nonces.previousEpochNonce());
      // Sorted for a byte-deterministic file (aids diffing / reproducibility).
      Map<String, Long> sorted = new TreeMap<>(opcertCounters);
      out.writeInt(sorted.size());
      for (Map.Entry<String, Long> entry : sorted.entrySet()) {
        out.writeUTF(entry.getKey());
        out.writeLong(entry.getValue());
      }
    }
    return bytes.toByteArray();
  }

  /**
   * Leniently parse a checkpoint, returning empty when it is absent, unreadable, or corrupt.
   *
   * <p>This is for diagnostic and internal consistency probes whose caller handles an invalid file
   * explicitly. Node startup MUST use {@link #readForResume}: treating a present-invalid sidecar as
   * merely absent can silently snapshot-seed across a retained-history gap and re-arm #78.
   */
  public static Optional<PraosNonceCheckpoint> readFrom(Path file) {
    if (!Files.isRegularFile(file)) {
      return Optional.empty();
    }
    try {
      long size = Files.size(file);
      if (size < MIN_FILE_BYTES || size > MAX_FILE_BYTES) {
        return Optional.empty();
      }
      byte[] encoded = new byte[(int) size];
      try (BufferedInputStream input = new BufferedInputStream(Files.newInputStream(file))) {
        int read = input.readNBytes(encoded, 0, encoded.length);
        if (read != encoded.length || input.read() != -1) {
          return Optional.empty();
        }
      }
      int payloadLength = encoded.length - DIGEST_LEN;
      byte[] payload = Arrays.copyOf(encoded, payloadLength);
      byte[] expected = Blake2b.hash256(payload);
      byte[] actual = Arrays.copyOfRange(encoded, payloadLength, encoded.length);
      if (!MessageDigest.isEqual(expected, actual)) {
        return Optional.empty();
      }
      try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
        int magic = in.readInt();
        boolean hasPreviousEpochNonce;
        if (magic == MAGIC) {
          hasPreviousEpochNonce = true;
        } else if (magic == MAGIC_BNP2) {
          // Backwards-compatible: BNP2 predates previousEpochNonce (Peras cert-validation state);
          // the missing nonce resumes as NEUTRAL, exactly as the 5-arg PraosNonces constructor.
          hasPreviousEpochNonce = false;
        } else {
          return Optional.empty();
        }
        long slot = in.readLong();
        int hashLen = in.readInt();
        if (hashLen != HASH_LEN) {
          return Optional.empty();
        }
        byte[] hash = in.readNBytes(hashLen);
        if (hash.length != hashLen) {
          return Optional.empty();
        }
        long epoch = in.readLong();
        Nonce epochNonce = readNonce(in);
        Nonce evolving = readNonce(in);
        Nonce candidate = readNonce(in);
        Nonce lab = readNonce(in);
        Nonce lastEpochBlock = readNonce(in);
        Nonce previousEpochNonce = hasPreviousEpochNonce ? readNonce(in) : Nonce.NEUTRAL;
        int count = in.readInt();
        if (count < 0 || count > MAX_OPCERT_COUNTERS) {
          return Optional.empty();
        }
        Map<String, Long> counters = new HashMap<>(Math.max(16, count));
        for (int i = 0; i < count; i++) {
          String issuer = in.readUTF();
          long counter = in.readLong();
          if (!isValidIssuer(issuer)
              || counter < 0
              || counters.putIfAbsent(issuer, counter) != null) {
            return Optional.empty();
          }
        }
        if (in.read() != -1) {
          return Optional.empty();
        }
        return Optional.of(
            new PraosNonceCheckpoint(
                slot,
                hash,
                epoch,
                new PraosNonces(
                    epochNonce, evolving, candidate, lab, lastEpochBlock, previousEpochNonce),
                counters));
      }
    } catch (IOException | IllegalArgumentException corrupt) {
      // The lenient parser reports truncated/corrupt data as empty. readForResume separately
      // distinguishes a truly absent file from this present-invalid result and stops startup.
      return Optional.empty();
    }
  }

  /**
   * Strict startup reader. An absent sidecar has no state to resume and returns empty; a present
   * but invalid sidecar stops startup instead of silently snapshot-seeding and re-arming the #78
   * nonce-gap failure.
   */
  public static Optional<PraosNonceCheckpoint> readForResume(Path file) {
    if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
      return Optional.empty();
    }
    Optional<PraosNonceCheckpoint> checkpoint = readFrom(file);
    if (checkpoint.isPresent()) {
      return checkpoint;
    }
    throw new IllegalStateException(
        "Praos nonce checkpoint "
            + file
            + " is present but invalid or legacy BNP1. Refuse resume: preserve the file for"
            + " diagnosis, then refold from a trustworthy snapshot with contiguous history and"
            + " regenerate a BNP3 checkpoint.");
  }

  private static void writeNonce(DataOutputStream out, Nonce nonce) throws IOException {
    byte[] v = nonce.value(); // NEUTRAL → empty
    out.writeInt(v.length);
    out.write(v);
  }

  private static Nonce readNonce(DataInputStream in) throws IOException {
    int len = in.readInt();
    if (len != 0 && len != NONCE_LEN) {
      throw new IOException("corrupt nonce length " + len);
    }
    if (len == 0) {
      return Nonce.NEUTRAL;
    }
    byte[] v = in.readNBytes(len);
    if (v.length != len) {
      throw new IOException("truncated nonce");
    }
    return new Nonce(v);
  }

  private static void validateNonce(String name, Nonce nonce) {
    Objects.requireNonNull(nonce, name + " nonce");
    int length = nonce.value().length;
    if (length != 0 && length != NONCE_LEN) {
      throw new IllegalArgumentException(
          name + " nonce must be neutral or exactly " + NONCE_LEN + " bytes, got " + length);
    }
  }

  private static boolean isValidIssuer(String issuer) {
    if (issuer.length() != ISSUER_HEX_LEN) {
      return false;
    }
    for (int i = 0; i < issuer.length(); i++) {
      char c = issuer.charAt(i);
      if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
        return false;
      }
    }
    return true;
  }
}
