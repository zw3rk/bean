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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.Objects;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * T17: {@code ChainStore.decodeMeta} recomputes the header-committed {@code block_body_hash} by
 * hashing the body segments straight from the positioned reader — no full block re-decode — and the
 * result is byte-identical to the full decodes ({@link SegwitBlock#computedBodyHash} for
 * Shelley..Babbage, {@link BlockView#computedBodyHash} for Conway and Dijkstra, including the
 * CIP-176 non-segregated fallback). One case per era, all from byte-exact .cbor fixtures.
 */
final class Regression_t17_chainstore_body_hash_segments {

  private static byte[] resource(String name) throws IOException {
    try (InputStream in =
        Regression_t17_chainstore_body_hash_segments.class.getResourceAsStream(name)) {
      if (in == null) {
        throw new IllegalStateException("fixture " + name + " not found");
      }
      return in.readAllBytes();
    }
  }

  /** First block of a real Shelley chunk: skip the era-tagged framing, keep the exact bytes. */
  private static byte[] shelleyBlock() throws IOException {
    byte[] chunk = resource("/mithril/history/shelley-209-first3.chunk");
    CborReader r = new CborReader(MemorySegment.ofArray(chunk));
    TxPartGrammar.skipEraBlock(r);
    return r.copyBytes(0, r.position());
  }

  /** Unwrap a tag-24 CBOR-in-CBOR framing to the exact inner era-tagged block bytes. */
  private static byte[] unwrapTag24(byte[] wrapped) {
    CborReader r = new CborReader(MemorySegment.ofArray(wrapped));
    long tag = r.readTag();
    if (tag != 24) {
      throw new IllegalStateException("expected tag 24, got " + tag);
    }
    return r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
  }

  private static byte[] decodedBodyHash(ChainStore store, byte[] raw) throws Exception {
    Method decodeMeta = ChainStore.class.getDeclaredMethod("decodeMeta", byte[].class);
    decodeMeta.setAccessible(true);
    Object meta;
    try {
      meta = decodeMeta.invoke(store, (Object) raw);
    } catch (java.lang.reflect.InvocationTargetException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException re) {
        throw re;
      }
      throw new AssertionError(cause);
    }
    Method bodyHash = meta.getClass().getMethod("bodyHash");
    return (byte[]) bodyHash.invoke(meta);
  }

  private void assertBodyHashEqualsFullDecode(ChainStore store, byte[] raw) throws Exception {
    CborReader r = new CborReader(MemorySegment.ofArray(raw));
    r.readArrayHeader();
    int arm = (int) r.readUInt();
    byte[] expected =
        arm <= 6
            ? SegwitBlock.decode(raw).computedBodyHash()
            : BlockView.decode(raw).computedBodyHash();
    assertArrayEquals(
        expected,
        decodedBodyHash(store, raw),
        "segment-hashed body hash must equal the full decode for arm " + arm);
  }

  @Test
  void segmentHashMatchesFullDecodeAcrossEras(@TempDir Path dir) throws Exception {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);
      assertBodyHashEqualsFullDecode(store, shelleyBlock());
      assertBodyHashEqualsFullDecode(
          store, Objects.requireNonNull(resource("/block/preview-alonzo-block-update.cbor")));
      assertBodyHashEqualsFullDecode(
          store, Objects.requireNonNull(resource("/block/preview-babbage-block-invalid.cbor")));
      assertBodyHashEqualsFullDecode(
          store,
          Objects.requireNonNull(
              resource("/com/zw3rk/bean/node/preprod-133883340.block.cbor")));
      assertBodyHashEqualsFullDecode(
          store, Objects.requireNonNull(resource("/leios/rb-81117-dijkstra.cbor")));
      // CIP-176 non-segregated body (tag-24 framed on the wire): the full-decode fallback path.
      assertBodyHashEqualsFullDecode(
          store,
          unwrapTag24(
              Objects.requireNonNull(resource("/leios/rb-67555-dijkstra-nonseg-330tx.cbor"))));
    }
  }
}
