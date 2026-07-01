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
package com.zw3rk.bean.index.leios;

import com.zw3rk.bean.index.IndexPoint;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

final class RocksDbLeiosCodecs {

  static final int SLOT_HASH_KEY_BYTES = Long.BYTES + LeiosBytes.HASH_32_LEN;

  private RocksDbLeiosCodecs() {}

  static byte[] intBytes(int value) {
    return ByteBuffer.allocate(Integer.BYTES).putInt(value).array();
  }

  static byte[] longBytes(long value) {
    return ByteBuffer.allocate(Long.BYTES).putLong(value).array();
  }

  static int readInt(byte[] bytes) {
    return ByteBuffer.wrap(bytes).getInt();
  }

  static long readLong(byte[] bytes) {
    return readLong(bytes, 0);
  }

  static long readLong(byte[] bytes, int offset) {
    return ByteBuffer.wrap(bytes, offset, Long.BYTES).getLong();
  }

  static byte[] slotKey(long slot) {
    return longBytes(slot);
  }

  static byte[] slotHashKey(long slot, byte[] hash) {
    byte[] h = LeiosBytes.copyHash32(hash, "hash");
    return ByteBuffer.allocate(SLOT_HASH_KEY_BYTES).putLong(slot).put(h).array();
  }

  static byte[] slotHashKey(IndexPoint point) {
    return slotHashKey(point.slot(), point.hash());
  }

  static byte[] hashFromSlotHashKey(byte[] key) {
    if (key.length != SLOT_HASH_KEY_BYTES) {
      throw new IllegalArgumentException(
          "slot/hash key must be " + SLOT_HASH_KEY_BYTES + " bytes, got " + key.length);
    }
    byte[] hash = new byte[LeiosBytes.HASH_32_LEN];
    System.arraycopy(key, Long.BYTES, hash, 0, hash.length);
    return hash;
  }

  static byte[] voteByEbKey(byte[] ebHash, byte[] voter) {
    byte[] eb = LeiosBytes.copyHash32(ebHash, "ebHash");
    byte[] v = LeiosBytes.copyNonEmpty(voter, "voter");
    return ByteBuffer.allocate(eb.length + v.length).put(eb).put(v).array();
  }

  static byte[] voteBySlotKey(long slot, byte[] ebHash, byte[] voter) {
    byte[] eb = LeiosBytes.copyHash32(ebHash, "ebHash");
    byte[] v = LeiosBytes.copyNonEmpty(voter, "voter");
    return ByteBuffer.allocate(Long.BYTES + eb.length + v.length)
        .putLong(slot)
        .put(eb)
        .put(v)
        .array();
  }

  static byte[] encodeEb(LeiosEb eb) {
    return write(
        out -> {
          out.write(eb.ebHash());
          out.writeLong(eb.slot());
          out.writeLong(eb.firstSeenSlot());
          out.writeInt(eb.txRefCount());
          out.writeLong(eb.totalTxBytes());
          writeBytes(out, eb.rawBytes());
        });
  }

  static LeiosEb decodeEb(byte[] bytes) {
    return read(
        bytes,
        in -> {
          byte[] hash = in.readNBytes(LeiosBytes.HASH_32_LEN);
          long slot = in.readLong();
          long firstSeenSlot = in.readLong();
          int txRefCount = in.readInt();
          long totalTxBytes = in.readLong();
          byte[] raw = readBytes(in);
          return new LeiosEb(hash, slot, firstSeenSlot, txRefCount, totalTxBytes, raw);
        });
  }

  static byte[] encodeTxRefs(LeiosEbTxRefs refs) {
    return write(
        out -> {
          out.write(refs.ebHash());
          List<byte[]> hashes = refs.txHashes();
          out.writeInt(hashes.size());
          for (byte[] hash : hashes) {
            out.write(LeiosBytes.copyHash32(hash, "txHash"));
          }
        });
  }

  static LeiosEbTxRefs decodeTxRefs(byte[] bytes) {
    return read(
        bytes,
        in -> {
          byte[] ebHash = in.readNBytes(LeiosBytes.HASH_32_LEN);
          int count = in.readInt();
          if (count < 0) {
            throw new IllegalArgumentException("negative tx-ref count " + count);
          }
          ArrayList<byte[]> hashes = new ArrayList<>(count);
          for (int i = 0; i < count; i++) {
            hashes.add(in.readNBytes(LeiosBytes.HASH_32_LEN));
          }
          return new LeiosEbTxRefs(ebHash, hashes);
        });
  }

  static byte[] encodeVote(LeiosVote vote) {
    return write(
        out -> {
          out.write(vote.ebHash());
          writeBytes(out, vote.voter());
          out.writeLong(vote.slot());
          writeBytes(out, vote.signature());
          writeBytes(out, vote.rawBytes());
        });
  }

  static LeiosVote decodeVote(byte[] bytes) {
    return read(
        bytes,
        in -> {
          byte[] ebHash = in.readNBytes(LeiosBytes.HASH_32_LEN);
          byte[] voter = readBytes(in);
          long slot = in.readLong();
          byte[] signature = readBytes(in);
          byte[] raw = readBytes(in);
          return new LeiosVote(ebHash, voter, slot, signature, raw);
        });
  }

  static byte[] encodeDecodeRate(LeiosDecodeRate rate) {
    return write(
        out -> {
          out.write(rate.ebHash());
          out.writeInt(rate.decodedTxs());
          out.writeInt(rate.totalTxs());
        });
  }

  static LeiosDecodeRate decodeDecodeRate(byte[] bytes) {
    return read(
        bytes,
        in -> {
          byte[] ebHash = in.readNBytes(LeiosBytes.HASH_32_LEN);
          int decodedTxs = in.readInt();
          int totalTxs = in.readInt();
          return new LeiosDecodeRate(ebHash, decodedTxs, totalTxs);
        });
  }

  static byte[] encodeRbCert(LeiosRbCert cert) {
    return write(
        out -> {
          out.writeLong(cert.point().slot());
          out.write(cert.point().hash());
          out.writeLong(cert.blockNo());
          writeOptionalBytes(out, cert.leiosCertRaw());
          writeOptionalBytes(out, cert.perasCertRaw());
        });
  }

  static LeiosRbCert decodeRbCert(byte[] bytes) {
    return read(
        bytes,
        in -> {
          long slot = in.readLong();
          byte[] hash = in.readNBytes(LeiosBytes.HASH_32_LEN);
          long blockNo = in.readLong();
          Optional<byte[]> leiosCert = readOptionalBytes(in);
          Optional<byte[]> perasCert = readOptionalBytes(in);
          return new LeiosRbCert(new IndexPoint(slot, hash), blockNo, leiosCert, perasCert);
        });
  }

  static byte[] encodeStatus(LeiosFollowerStatus status) {
    return write(
        out -> {
          out.writeBoolean(status.enabled());
          writeString(out, status.state());
          out.writeLong(status.highWaterSlot());
          out.writeLong(status.lastReconnectMillis());
          if (status.lastError().isPresent()) {
            out.writeBoolean(true);
            writeString(out, status.lastError().orElseThrow());
          } else {
            out.writeBoolean(false);
          }
        });
  }

  static LeiosFollowerStatus decodeStatus(byte[] bytes) {
    return read(
        bytes,
        in -> {
          boolean enabled = in.readBoolean();
          String state = readString(in);
          long highWaterSlot = in.readLong();
          long lastReconnectMillis = in.readLong();
          Optional<String> lastError =
              in.readBoolean() ? Optional.of(readString(in)) : Optional.empty();
          return new LeiosFollowerStatus(
              enabled, state, highWaterSlot, lastReconnectMillis, lastError);
        });
  }

  static boolean startsWith(byte[] bytes, byte[] prefix) {
    if (bytes.length < prefix.length) {
      return false;
    }
    for (int i = 0; i < prefix.length; i++) {
      if (bytes[i] != prefix[i]) {
        return false;
      }
    }
    return true;
  }

  static byte[] utf8(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }

  private static void writeBytes(DataOutputStream out, byte[] bytes) throws IOException {
    out.writeInt(bytes.length);
    out.write(bytes);
  }

  private static byte[] readBytes(DataInputStream in) throws IOException {
    int len = in.readInt();
    if (len < 0) {
      throw new IllegalArgumentException("negative byte-array length " + len);
    }
    return in.readNBytes(len);
  }

  private static void writeOptionalBytes(DataOutputStream out, Optional<byte[]> bytes)
      throws IOException {
    if (bytes.isPresent()) {
      out.writeBoolean(true);
      writeBytes(out, bytes.orElseThrow());
    } else {
      out.writeBoolean(false);
    }
  }

  private static Optional<byte[]> readOptionalBytes(DataInputStream in) throws IOException {
    return in.readBoolean() ? Optional.of(readBytes(in)) : Optional.empty();
  }

  private static void writeString(DataOutputStream out, String value) throws IOException {
    writeBytes(out, value.getBytes(StandardCharsets.UTF_8));
  }

  private static String readString(DataInputStream in) throws IOException {
    return new String(readBytes(in), StandardCharsets.UTF_8);
  }

  private static byte[] write(IoWriter writer) {
    try {
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      try (DataOutputStream out = new DataOutputStream(bytes)) {
        writer.write(out);
      }
      return bytes.toByteArray();
    } catch (IOException e) {
      throw new IllegalStateException("unexpected in-memory Leios codec write failure", e);
    }
  }

  private static <T> T read(byte[] bytes, IoReader<T> reader) {
    try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
      return reader.read(in);
    } catch (IOException e) {
      throw new IllegalArgumentException("invalid encoded Leios value", e);
    }
  }

  @FunctionalInterface
  private interface IoWriter {
    void write(DataOutputStream out) throws IOException;
  }

  @FunctionalInterface
  private interface IoReader<T> {
    T read(DataInputStream in) throws IOException;
  }
}
