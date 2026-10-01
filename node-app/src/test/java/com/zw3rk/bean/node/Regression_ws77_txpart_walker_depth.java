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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.leios.DijkstraBlock;
import com.zw3rk.bean.consensus.leios.LeiosEbTx;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.consensus.runtime.StandaloneTxEnvelope;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * WS77 (WS75-REVIEW F1, High) — a transaction body nested through sub-transactions must never throw
 * {@link StackOverflowError} on any path that decodes peer or client bytes.
 *
 * <p>The input is the reviewer's ({@code logs/ws75-review-deep-nesting.log}): a body {@code (a1 17
 * 81 81)ⁿ a1 00 9f ff}, {@code n} = 100 000 (400 KB), each level {@code {23: [[ body ]]}}. Upstream
 * reads {@code sub_transactions} only in a top-level body (cardano-ledger {@code d93c6546} {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:438-440}, {@code 23 | STopTx <-
 * sTxLevel}); in a sub-transaction body key 23 is "Unknown field key" ({@code :471}; {@code
 * Decoding/Decoder.hs:1273}), and Conway's body has no key 23 at all. So every path refuses this
 * body. Bean's {@code TxPartGrammar} walker followed key 23 at every level and overflowed the stack
 * before any hash check; an {@link Error} passes every {@code catch (RuntimeException)} guard on
 * the fetch, chain-select and ingest paths.
 *
 * <p>Each entry point runs on a platform thread with a 1 MiB stack (the Linux x86_64 default), so
 * the outcome does not depend on the JIT. The outcome is the clean one: a {@link RuntimeException}
 * refusal, or, where the path contains a refused transaction or only frames it, a normal return.
 */
final class Regression_ws77_txpart_walker_depth {

  private static final int DEPTH = 100_000;
  private static final long STACK_BYTES = 1L << 20;

  /** {@code {23: [[ {23: [[ … {0: 9f ff} … ]] } ]]}}, {@code depth} levels of key 23. */
  static byte[] nestedBody(int depth) {
    ByteArrayOutputStream o = new ByteArrayOutputStream(4 * depth + 4);
    for (int i = 0; i < depth; i++) {
      o.write(0xa1); // map(1)
      o.write(0x17); // key 23
      o.write(0x81); // [ sub_transaction ]
      o.write(0x81); // sub_transaction = [ body ]
    }
    o.writeBytes(new byte[] {(byte) 0xa1, 0x00, (byte) 0x9f, (byte) 0xff}); // {0: 9f ff}
    return o.toByteArray();
  }

  private static byte[] cat(byte[]... parts) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      o.writeBytes(p);
    }
    return o.toByteArray();
  }

  private static byte[] bytes(int... b) {
    byte[] out = new byte[b.length];
    for (int i = 0; i < b.length; i++) {
      out[i] = (byte) b[i];
    }
    return out;
  }

  private static final byte[] BODY = nestedBody(DEPTH);
  private static final byte[] BODIES = cat(bytes(0x81), BODY);

  /** {@code [blockArm, [header {}, [body], [{}], {}, []]]}: the split runs before the header. */
  private static byte[] block(int arm) {
    return cat(bytes(0x82, arm, 0x85, 0xa0), BODIES, bytes(0x81, 0xa0, 0xa0, 0x80));
  }

  private static final byte[] DIJKSTRA_BLOCK = block(8);
  private static final byte[] CONWAY_BLOCK = block(7);

  /** The segregated segments of either block. */
  private static final List<byte[]> SEGMENTS =
      List.of(BODIES, bytes(0x81, 0xa0), bytes(0xa0), bytes(0x80));

  /** Conway standalone {@code [body, {}, true, null]}; Dijkstra {@code [body, {}, null]}. */
  private static final byte[] CONWAY_TX = cat(bytes(0x84), BODY, bytes(0xa0, 0xf5, 0xf6));

  private static final byte[] DIJKSTRA_TX = cat(bytes(0x83), BODY, bytes(0xa0, 0xf6));

  private static final Consumer<Object> REFUSED = null;

  private static Arguments refused(String entry, Callable<?> call) {
    return Arguments.of(entry, call, REFUSED);
  }

  private static Arguments returns(String entry, Callable<?> call, Consumer<Object> check) {
    return Arguments.of(entry, call, check);
  }

  static Stream<Arguments> entryPoints() {
    return Stream.of(
        // BlockFetch: a fetched block is split before its header or body hash is looked at.
        refused("BlockView.decode, Dijkstra arm", () -> BlockView.decode(DIJKSTRA_BLOCK)),
        refused("BlockView.decode, Conway arm", () -> BlockView.decode(CONWAY_BLOCK)),
        refused("SegwitBlock.decode, Dijkstra arm", () -> SegwitBlock.decode(DIJKSTRA_BLOCK)),
        refused("DijkstraBlock.decode", () -> DijkstraBlock.decode(DIJKSTRA_BLOCK)),
        // Chunk framing: ImmutableDB / Mithril chunks.
        refused("ImmutableChunk.blocks", () -> ImmutableChunk.blocks(DIJKSTRA_BLOCK)),
        refused(
            "ImmutableChunk.blockSlices",
            () -> ImmutableChunk.blockSlices(MemorySegment.ofArray(DIJKSTRA_BLOCK))),
        // Block-body decode: a Conway body (version 9) contains the transaction it refuses.
        returns(
            "ConwayBlockBody.decode at 9",
            () -> ConwayBlockBody.decode(SEGMENTS),
            body -> {
              List<ConwayBlockBody.BlockTransaction> txs = ((ConwayBlockBody) body).transactions();
              assertEquals(1, txs.size());
              assertFalse(txs.get(0).decoded(), "contained as refused");
            }),
        refused("ConwayBlockBody.decode at 12", () -> ConwayBlockBody.decode(SEGMENTS, false, 12)),
        // Mempool admission (N2N and N2C), at the tip era's major.
        refused("Mempool.Tx.decode, Conway tx at major 10", () -> Mempool.Tx.decode(CONWAY_TX, 10)),
        refused(
            "Mempool.Tx.decode, Dijkstra tx at major 12", () -> Mempool.Tx.decode(DIJKSTRA_TX, 12)),
        refused("ConwayTx.decodeTransaction", () -> ConwayTx.decodeTransaction(CONWAY_TX)),
        // N2N TxSubmission2 ingest. At the Conway arm (version 9) the envelope is only framed and
        // the body hashed; Conway admission then refuses key 23.
        returns(
            "txIdOf, Conway arm",
            () -> txIdOf(CONWAY_TX, TxSubmission2.CONWAY_ERA),
            id -> assertArrayEquals(Blake2b.hash256(BODY), (byte[]) id)),
        refused("txIdOf, Dijkstra arm", () -> txIdOf(DIJKSTRA_TX, TxSubmission2.DIJKSTRA_ERA)),
        // Leios EB closure decode: Gate B, the EB inspection, and the folds' envelope reader.
        refused(
            "DijkstraTx.decodeTransaction (Gate B)",
            () -> DijkstraTx.decodeTransaction(DIJKSTRA_TX)),
        refused("LeiosEbTx.inspect", () -> LeiosEbTx.inspect(DIJKSTRA_TX)),
        refused("StandaloneTxEnvelope.open", () -> StandaloneTxEnvelope.open(DIJKSTRA_TX)),
        refused("DijkstraTx.decodeBody", () -> DijkstraTx.decodeBody(BODY)),
        returns(
            "DijkstraTx.hasSubTransactions",
            () -> DijkstraTx.hasSubTransactions(BODY),
            has -> assertTrue((Boolean) has)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("entryPoints")
  void theReviewersDeepBodyIsRefusedWithoutOverflowingTheStack(
      String entry, Callable<?> call, Consumer<Object> check) {
    Object[] result = {null};
    Throwable thrown = onSmallStack(() -> result[0] = call.call());
    if (thrown instanceof Error error) {
      throw new AssertionError(entry + " threw " + error.getClass().getName(), error);
    }
    if (check == REFUSED) {
      assertInstanceOf(RuntimeException.class, thrown, entry + " refuses");
    } else {
      assertNull(thrown, entry + " returns");
      check.accept(result[0]);
    }
  }

  /** What {@code call} threw on a 1 MiB platform-thread stack, or {@code null}. */
  private static Throwable onSmallStack(Callable<?> call) {
    Throwable[] thrown = {null};
    Thread t =
        new Thread(
            null,
            () -> {
              try {
                call.call();
              } catch (Throwable e) {
                thrown[0] = e;
              }
            },
            "ws77-small-stack",
            STACK_BYTES);
    t.start();
    try {
      t.join();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
    return thrown[0];
  }

  private static final Method TX_ID_OF_AT_ARM = txIdOfAtArm();

  private static Method txIdOfAtArm() {
    try {
      Method m = TxSubmission2Server.class.getDeclaredMethod("txIdOf", byte[].class, int.class);
      m.setAccessible(true);
      return m;
    } catch (NoSuchMethodException e) {
      throw new IllegalStateException("TxSubmission2Server has no per-era-arm txIdOf", e);
    }
  }

  /** The N2N ingest's private {@code txIdOf(tx, eraArm)}; an {@link Error} is rethrown as is. */
  private static byte[] txIdOf(byte[] tx, int eraArm) throws Exception {
    try {
      return (byte[]) TX_ID_OF_AT_ARM.invoke(null, tx, eraArm);
    } catch (InvocationTargetException e) {
      if (e.getCause() instanceof Error error) {
        throw error;
      }
      throw (Exception) e.getCause();
    }
  }
}
