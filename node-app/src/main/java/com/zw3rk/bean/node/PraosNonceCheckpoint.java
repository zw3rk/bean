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
import java.util.Optional;
import java.util.TreeMap;

/**
 * The persisted Praos nonce state at a <b>settled</b> chain point — the #78 fix. bean's per-peer
 * header validators ({@link PeerHeaderValidator}) seed at the bootstrap snapshot's {@link
 * PraosNonces} and evolve η block-by-block. On a resume/restart a fresh validator re-derives η by
 * {@linkplain PeerHeaderValidator#fastForwardThrough fast-forwarding} the on-disk header chain from
 * the snapshot seed. That re-derivation is only correct when the retained chain is
 * <em>contiguous</em> with the snapshot: when the chain store's earliest retained block sits above
 * the snapshot (a stale db vs. a swapped-in older snapshot, or a multi-epoch gap), the fast-forward
 * silently <em>skips</em> the gap's blocks, evolves a wrong η, and VRF-false-rejects the canonical
 * next block — wedging the follow (the production outage this fixes; RCA: the chain store's first
 * block was ~10 epochs above the seed).
 *
 * <p>Checkpointing the settled-tip {@link PraosNonces} (with its epoch and the CONS-5 op-cert
 * counters, keyed by the settled point) decouples the resume η from the snapshot: a resume seeds
 * the validators at the checkpoint's <em>actual</em> η — no multi-epoch re-derivation, and no
 * dependence on the retained chain reaching all the way back to the snapshot. It is written as the
 * settled frontier advances and read on resume ({@link SettledNonceCheckpointer}).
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
  private static final int MAX_HASH_LEN = 64;
  private static final int MAX_NONCE_LEN = 64;

  /** Defensive copies: the record shares no mutable array/map with its caller. */
  public PraosNonceCheckpoint {
    hash = hash.clone();
    opcertCounters = Map.copyOf(opcertCounters);
  }

  /** The checkpoint point's hash (a fresh copy; callers must not mutate the returned array). */
  @Override
  public byte[] hash() {
    return hash.clone();
  }

  /**
   * The canonical checkpoint file for a node's state directory: {@code <dbDir>/praos-nonce}. Callers
   * MUST derive the path from the instance's {@code --db-dir} (FullNodeMain:339 — "the per-node
   * state directory under which EVERYTHING this instance owns flows"), never from {@code
   * db/<network>}: two co-located instances on the same network but different {@code --db-dir} would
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
      if (hashLen < 0 || hashLen > MAX_HASH_LEN) {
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
      if (count < 0) {
        return Optional.empty();
      }
      Map<String, Long> counters = new HashMap<>(Math.max(16, count * 2));
      for (int i = 0; i < count; i++) {
        String issuer = in.readUTF();
        counters.put(issuer, in.readLong());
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
    if (len < 0 || len > MAX_NONCE_LEN) {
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
}
