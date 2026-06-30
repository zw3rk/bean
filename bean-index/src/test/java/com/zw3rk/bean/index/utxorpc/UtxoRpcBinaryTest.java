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
package com.zw3rk.bean.index.utxorpc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryBlockStore;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The UtxoRPC Connect binary-protobuf transport (application/proto) — #29 (rules 4/8). */
final class UtxoRpcBinaryTest {

  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);

  private InMemoryIndex index() {
    InMemoryIndex index = new InMemoryIndex();
    index.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(0x10, List.of(), List.of(Fixtures.adaOut(addrA, 1_000_000L)))))));
    return index;
  }

  private static byte[] postProto(String base, String path, byte[] body) throws Exception {
    HttpResponse<byte[]> r =
        HttpClient.newHttpClient()
            .send(
                HttpRequest.newBuilder(URI.create(base + path))
                    .header("Content-Type", "application/proto")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build(),
                HttpResponse.BodyHandlers.ofByteArray());
    assertEquals(200, r.statusCode());
    return r.body();
  }

  @Test
  void readUtxosBinary() throws Exception {
    try (UtxoRpcServer server = new UtxoRpcServer(index())) {
      String base = "http://127.0.0.1:" + server.start(0);
      // ReadUtxosRequest { keys = [ TxoRef { hash=txId(0x10), index=0 } ] }
      byte[] txoRef = new Protobuf().bytes(1, Fixtures.txId(0x10)).varint(2, 0).toByteArray();
      byte[] request = new Protobuf().message(1, txoRef).toByteArray();

      byte[] resp = postProto(base, "/utxorpc.v1alpha.query.QueryService/ReadUtxos", request);
      U5cTxoRef ref = firstTxoRef(resp);
      assertArrayEquals(Fixtures.txId(0x10), ref.hash(), "response carries the queried txo_ref");
      assertEquals(0, ref.index());
    }
  }

  @Test
  void readTipBinary() throws Exception {
    try (UtxoRpcServer server = new UtxoRpcServer(index())) {
      String base = "http://127.0.0.1:" + server.start(0);
      byte[] resp = postProto(base, "/utxorpc.v1alpha.sync.SyncService/ReadTip", new byte[0]);
      assertEquals(100, tipSlot(resp), "BlockRef.slot");
    }
  }

  /**
   * #32 crosscheck: the binary application/proto responses are byte-identical whether served by the
   * default Helidon transport or the legacy JDK transport ({@code --legacy-http}) — the raw protobuf
   * wire must not vary by transport.
   */
  @Test
  void respondsIdenticallyOnBothTransports() throws Exception {
    try (UtxoRpcServer helidon = new UtxoRpcServer(index());
        UtxoRpcServer legacy = new UtxoRpcServer(index())) {
      String hBase = "http://127.0.0.1:" + helidon.start(0, null, false);
      String jBase = "http://127.0.0.1:" + legacy.start(0, null, true);
      byte[] readUtxosReq =
          new Protobuf()
              .message(1, new Protobuf().bytes(1, Fixtures.txId(0x10)).varint(2, 0).toByteArray())
              .toByteArray();
      assertArrayEquals(
          postProto(jBase, "/utxorpc.v1alpha.sync.SyncService/ReadTip", new byte[0]),
          postProto(hBase, "/utxorpc.v1alpha.sync.SyncService/ReadTip", new byte[0]),
          "ReadTip proto bytes differ by transport");
      assertArrayEquals(
          postProto(jBase, "/utxorpc.v1alpha.query.QueryService/ReadUtxos", readUtxosReq),
          postProto(hBase, "/utxorpc.v1alpha.query.QueryService/ReadUtxos", readUtxosReq),
          "ReadUtxos proto bytes differ by transport");
    }
  }

  @Test
  void fetchBlockBinaryReturnsNativeBytes() throws Exception {
    InMemoryBlockStore store = new InMemoryBlockStore(8);
    byte[] hash = Fixtures.txId(0xBB); // a 32-byte stand-in block hash
    byte[] block = new byte[] {(byte) 0x82, 0x07, (byte) 0x80};
    store.put(0, hash, block);

    try (UtxoRpcServer server = new UtxoRpcServer(index(), store)) {
      String base = "http://127.0.0.1:" + server.start(0);
      // FetchBlockRequest { ref = [ BlockRef { hash=... (field 2) } ] }
      byte[] blockRef = new Protobuf().bytes(2, hash).toByteArray();
      byte[] request = new Protobuf().message(1, blockRef).toByteArray();

      byte[] resp = postProto(base, "/utxorpc.v1alpha.sync.SyncService/FetchBlock", request);
      assertArrayEquals(
          block, firstNativeBytes(resp), "AnyChainBlock.native_bytes is the raw block");
    }
  }

  // ---- response decoders (mirror the U5cProto field numbers) ---------------

  private static U5cTxoRef firstTxoRef(byte[] resp) {
    for (byte[] anyUtxo : repeatedLen(resp, 1)) { // ReadUtxosResponse.items
      for (byte[] txoRef : repeatedLen(anyUtxo, 2)) { // AnyUtxoData.txo_ref
        byte[] hash = new byte[0];
        long index = 0;
        Protobuf.Reader r = new Protobuf.Reader(txoRef);
        while (r.hasMore()) {
          long key = r.key();
          int f = (int) (key >>> 3);
          int w = (int) (key & 7);
          if (f == 1 && w == 2) {
            hash = r.lenBytes();
          } else if (f == 2 && w == 0) {
            index = r.varint();
          } else {
            r.skip(w);
          }
        }
        return new U5cTxoRef(hash, index);
      }
    }
    throw new AssertionError("no items in response");
  }

  private static long tipSlot(byte[] resp) {
    for (byte[] blockRef : repeatedLen(resp, 1)) { // ReadTipResponse.tip
      Protobuf.Reader r = new Protobuf.Reader(blockRef);
      while (r.hasMore()) {
        long key = r.key();
        int f = (int) (key >>> 3);
        int w = (int) (key & 7);
        if (f == 1 && w == 0) {
          return r.varint(); // BlockRef.slot
        }
        r.skip(w);
      }
    }
    throw new AssertionError("no tip in response");
  }

  private static byte[] firstNativeBytes(byte[] resp) {
    for (byte[] anyBlock : repeatedLen(resp, 1)) { // FetchBlockResponse.block
      for (byte[] native_ : repeatedLen(anyBlock, 1)) { // AnyChainBlock.native_bytes
        return native_;
      }
    }
    throw new AssertionError("no block in response");
  }

  /** All length-delimited values for {@code field} in {@code msg}, in order. */
  private static List<byte[]> repeatedLen(byte[] msg, int field) {
    List<byte[]> out = new java.util.ArrayList<>();
    Protobuf.Reader r = new Protobuf.Reader(msg);
    while (r.hasMore()) {
      long key = r.key();
      int f = (int) (key >>> 3);
      int w = (int) (key & 7);
      if (f == field && w == 2) {
        out.add(r.lenBytes());
      } else {
        r.skip(w);
      }
    }
    return out;
  }
}
