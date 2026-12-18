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
package com.zw3rk.bean.node.pq;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.pq.IogMlDsaSum6Kes;
import com.zw3rk.bean.crypto.pq.PqSum6Kes;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Persisted {@link PqSum6Kes} evolution: evolve a key forward to a target period (each {@link
 * PqSum6Kes#evolve()} erases the prior period's material) and atomically replace its TextEnvelope
 * file, so a {@code SIGHUP} reload or a restart picks up exactly the evolved period — never a
 * torn write.
 *
 * <p>The envelope byte format is {@code PqWalletKeys}'s: JSON {@code type} / {@code description}
 * / {@code cborHex}, where {@code cborHex} is the CBOR array {@code [period, data]}. The file's
 * original {@code type} string is preserved across rewrites (bursa names several KES envelope
 * types for the two variants; see {@link PqPoolKeys}).
 *
 * <p>Atomicity: write a temp file in the same directory, {@code fsync} it, then {@link Files#move}
 * with {@code ATOMIC_MOVE|REPLACE_EXISTING} (falling back to a plain replace only where the
 * filesystem refuses atomic moves), then best-effort {@code fsync} the directory.
 */
public final class PqKesStore {

  private static final Pattern TYPE = Pattern.compile("\"type\"\\s*:\\s*\"([^\"]+)\"");
  private static final Pattern CBOR_HEX = Pattern.compile("\"cborHex\"\\s*:\\s*\"([0-9a-fA-F]+)\"");

  private PqKesStore() {}

  /** The envelope {@code type} naming {@code file}, or {@code fallback} when unreadable/absent. */
  public static String envelopeType(Path file, String fallback) {
    try {
      Matcher m = TYPE.matcher(Files.readString(file, StandardCharsets.UTF_8));
      return m.find() ? m.group(1) : fallback;
    } catch (IOException e) {
      return fallback;
    }
  }

  /** The envelope JSON for an IOG-profile key under {@code type} (same {@code [period, data]}). */
  public static String envelopeJson(String type, IogMlDsaSum6Kes key) {
    byte[] secret =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(key.period())
            .writeBytes(key.storedBytes())
            .toByteArray();
    return "{\n    \"type\": \""
        + type
        + "\",\n    \"description\": \"KES Signing Key (ML-DSA-44, IOG profile)\",\n    \"cborHex\": \""
        + HexFormat.of().formatHex(secret)
        + "\"\n}\n";
  }

  /** The envelope JSON for {@code key} under {@code type}, in {@code PqWalletKeys} layout. */
  public static String envelopeJson(String type, PqSum6Kes key) {
    byte[] secret =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(key.period())
            .writeBytes(key.storedBytes())
            .toByteArray();
    return "{\n    \"type\": \""
        + type
        + "\",\n    \"description\": \"KES Signing Key (post-quantum, experimental)\",\n    \"cborHex\": \""
        + HexFormat.of().formatHex(secret)
        + "\"\n}\n";
  }

  /**
   * The {@code [period, data]} payload of a KES signing envelope file. Returns the period and
   * data via {@code periodOut}/{@code dataOut} single-element holders, or {@code null} elements
   * when the file is not a well-formed KES envelope.
   */
  public static void readKesPayload(Path file, long[] periodOut, byte[][] dataOut)
      throws IOException {
    Matcher m = CBOR_HEX.matcher(Files.readString(file, StandardCharsets.UTF_8));
    if (!m.find()) {
      throw new IOException("no cborHex in TextEnvelope " + file);
    }
    byte[] cbor = HexFormat.of().parseHex(m.group(1));
    com.zw3rk.bean.cbor.CborReader reader = new com.zw3rk.bean.cbor.CborReader(MemorySegment.ofArray(cbor));
    if (reader.readArrayHeader() != 2) {
      throw new IOException(file + ": KES secret must be the array [period, data]");
    }
    periodOut[0] = reader.readUInt();
    dataOut[0] = com.zw3rk.bean.cbor.CborSegments.bytes(reader.readByteString());
    if (reader.hasRemaining()) {
      throw new IOException(file + ": trailing bytes after KES secret");
    }
  }

  /**
   * Evolve {@code current} forward to {@code targetPeriod} (absolute stored period), persist the
   * result atomically to {@code kesSkeyFile} under {@code type}, and return the evolved key. The
   * input key is consumed (erased period by period) — its successor is the return value. When
   * already at {@code targetPeriod} the file is still rewritten identically? No — a no-op target
   * leaves the file untouched and returns {@code current} unconsumed.
   */
  public static synchronized PqSum6Kes evolveAndPersist(
      Path kesSkeyFile, String type, PqSum6Kes current, long targetPeriod) throws IOException {
    if (targetPeriod < current.period()) {
      throw new IllegalArgumentException(
          "cannot evolve KES backwards from period " + current.period() + " to " + targetPeriod);
    }
    if (targetPeriod == current.period()) {
      return current;
    }
    PqSum6Kes evolved = current;
    while (evolved.period() < targetPeriod) {
      evolved = evolved.evolve();
    }
    persist(kesSkeyFile, type, evolved);
    return evolved;
  }

  /**
   * IOG-profile form of {@link #evolveAndPersist(Path, String, PqSum6Kes, long)}: evolve an
   * {@link IogMlDsaSum6Kes} forward and persist it atomically under {@code type}.
   */
  public static synchronized IogMlDsaSum6Kes evolveAndPersist(
      Path kesSkeyFile, String type, IogMlDsaSum6Kes current, long targetPeriod)
      throws IOException {
    if (targetPeriod < current.period()) {
      throw new IllegalArgumentException(
          "cannot evolve KES backwards from period " + current.period() + " to " + targetPeriod);
    }
    if (targetPeriod == current.period()) {
      return current;
    }
    IogMlDsaSum6Kes evolved = current;
    while (evolved.period() < targetPeriod) {
      evolved = evolved.evolve();
    }
    persist(kesSkeyFile, type, evolved);
    return evolved;
  }

  /** Atomically replace {@code file} with the IOG envelope of {@code key}. */
  public static void persist(Path file, String type, IogMlDsaSum6Kes key) throws IOException {
    persistEnvelope(file, envelopeJson(type, key));
  }

  /** Atomically replace {@code file} with the envelope of {@code key} (temp + fsync + move). */
  public static void persist(Path file, String type, PqSum6Kes key) throws IOException {
    persistEnvelope(file, envelopeJson(type, key));
  }

  private static void persistEnvelope(Path file, String jsonText) throws IOException {
    Path dir = file.toAbsolutePath().getParent();
    if (dir == null) {
      throw new IOException("KES key file has no parent directory: " + file);
    }
    Path tmp =
        Files.createTempFile(dir, "." + file.getFileName().toString() + ".kes-", ".tmp");
    boolean moved = false;
    try {
      byte[] json = jsonText.getBytes(StandardCharsets.UTF_8);
      try (FileChannel ch =
          FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
        ch.write(ByteBuffer.wrap(json));
        ch.force(true);
      }
      try {
        Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (AtomicMoveNotSupportedException unsupported) {
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
      }
      moved = true;
      fsyncDir(dir);
    } finally {
      if (!moved) {
        Files.deleteIfExists(tmp);
      }
    }
  }

  private static void fsyncDir(Path dir) {
    try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
      ch.force(true);
    } catch (IOException | RuntimeException ignored) {
      // Directory fsync is best-effort (unsupported on some filesystems); the file fsync above
      // is the load-bearing half.
    }
  }
}
