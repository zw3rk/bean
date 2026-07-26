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

import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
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
 * {@code "BNP1"}, then the point (slot + hash), epoch, the five nonces (each length-prefixed; empty
 * = {@link Nonce#NEUTRAL}), and the op-cert counters (sorted for a deterministic file).
 *
 * @param slot the settled point's absolute slot — the tip this state is valid at
 * @param hash the settled point's block hash (a resume positions a caught-up peer here)
 * @param epoch the epoch {@code slot} falls in (the validator's {@code currentEpoch} at this point)
 * @param nonces the full Praos nonce tuple evolved through the block at {@code (slot, hash)}
 * @param opcertCounters per-issuer (hex pool id) last op-cert counter in force at this point
 */
public record PraosNonceCheckpoint(
    long slot, byte[] hash, long epoch, PraosNonces nonces, Map<String, Long> opcertCounters) {

  private static final int MAGIC = 0x424E5031; // "BNP1" — bean nonce/praos checkpoint v1
  private static final int HASH_LEN = 32;
  private static final int NONCE_LEN = 32;
  private static final int ISSUER_HEX_LEN = 56;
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
      try (DataOutputStream out =
          new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(tmp)))) {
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
        // Sorted for a byte-deterministic file (aids diffing / reproducibility).
        Map<String, Long> sorted = new TreeMap<>(opcertCounters);
        out.writeInt(sorted.size());
        for (Map.Entry<String, Long> e : sorted.entrySet()) {
          out.writeUTF(e.getKey());
          out.writeLong(e.getValue());
        }
      }
      Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException e) {
      throw new UncheckedIOException("writing Praos nonce checkpoint to " + file + " failed", e);
    }
  }

  /**
   * Read a checkpoint, or empty when the file is absent or unreadable/corrupt. A corrupt or
   * wrong-magic sidecar is treated as absent (fail-safe: the resume falls back to the snapshot seed
   * — never to a bogus η), never fatal.
   */
  public static Optional<PraosNonceCheckpoint> readFrom(Path file) {
    if (!Files.isRegularFile(file)) {
      return Optional.empty();
    }
    try (DataInputStream in =
        new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
      if (in.readInt() != MAGIC) {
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
              new PraosNonces(epochNonce, evolving, candidate, lab, lastEpochBlock),
              counters));
    } catch (IOException | IllegalArgumentException corrupt) {
      // A truncated/corrupt sidecar (e.g. a crash before ATOMIC_MOVE completed on a platform that
      // doesn't honour it) is treated as absent — the resume falls back to the snapshot seed.
      return Optional.empty();
    }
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
