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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetch;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchMessage;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Preprod block at slot 133883340 (chunk 06198, height 5183974) carries a native script whose CBOR
 * container depth is 10 773. cardano-node accepted the block. The boot reader and the follow
 * decoder must accept it too.
 *
 * <p>The bytes are the one block, cut from the public preprod ImmutableDB chunk, and transaction 3
 * re-framed as a standalone Conway transaction {@code [body, witness_set, true, null]}.
 */
class Regression_ws31_preprod_block_cbor_depth {

  private static final HexFormat HEX = HexFormat.of();
  private static final long SLOT = 133_883_340L;
  private static final long BLOCK_NO = 5_183_974L;
  private static final byte[] BLOCK_HASH =
      HEX.parseHex("bac1660208e7a8f63fc7caf97cfefcd3066a517d3ca4d971e1b316d1e43708e5");
  private static final byte[] TX_HASH =
      HEX.parseHex("f90dce5765108da976abdbb9fc618f9a6ffd9fa4d93b2f288eed1808545424c9");
  /** Witness key 1, the single {@code script_all} chain, tag 258 excluded. */
  private static final int NATIVE_SCRIPT_BYTES = 16_181;

  @Test
  void bootReplayReadsTheBlock() throws IOException {
    byte[] bare = resource("preprod-133883340.block.cbor");
    var blocks = ImmutableChunk.blocks(bare);
    assertEquals(1, blocks.size());
    assertEquals(7, blocks.get(0).eraTag());
    assertArrayEquals(bare, blocks.get(0).raw());
  }

  @Test
  void followDecodesTheFetchedBlock() throws IOException {
    byte[] bare = resource("preprod-133883340.block.cbor");
    // BlockFetch carries the block as tag 24 around the same bytes the chunk stores bare.
    byte[] wire = BlockFetch.block(bare);
    BlockFetchMessage.Block message =
        assertInstanceOf(
            BlockFetchMessage.Block.class,
            BlockFetch.decode(new CborReader(MemorySegment.ofArray(wire))));
    NodeFollower.DecodedBlock decoded =
        NodeFollower.validateFetchedBlock(
            message.raw(), BLOCK_HASH, Point.at(SLOT, BLOCK_HASH), false);
    assertEquals(SLOT, decoded.view().header().slot());
    assertEquals(BLOCK_NO, decoded.view().header().blockNo());
    assertEquals(7, decoded.view().eraIndex());
    var tx = decoded.body().transactions().get(3);
    assertTrue(tx.decoded(), () -> "tx 3 did not decode: " + tx.decodeFailure());
    assertArrayEquals(TX_HASH, tx.tx().txId());
    assertEquals(1, tx.witnessSet().nativeScripts().size());
    assertEquals(NATIVE_SCRIPT_BYTES, tx.witnessSet().nativeScripts().get(0).rawScript().length);
    // Phase-1 walks the same tree. The leaf key did not sign, so the script is unsatisfied,
    // and the walk must finish (it is iterative) rather than overflow the follower thread.
    assertFalse(
        tx.witnessSet()
            .nativeScripts()
            .get(0)
            .script()
            .satisfied(Set.of(), OptionalLong.empty(), OptionalLong.empty()));
  }

  @Test
  void txSubmissionDecodesTheTransaction() throws IOException {
    ConwayTx.DecodedTransaction tx =
        ConwayTx.decodeTransaction(resource("preprod-133883340.tx3.cbor"));
    assertArrayEquals(TX_HASH, tx.body().txId());
    assertTrue(tx.valid());
    assertEquals(1, tx.witnessSet().nativeScripts().size());
    assertEquals(NATIVE_SCRIPT_BYTES, tx.witnessSet().nativeScripts().get(0).rawScript().length);
  }

  /**
   * Conway egress does not re-encode the block. A depth failure inside {@code decode} is caught and
   * the original bytes are forwarded; this must stay a no-op once decode succeeds too.
   */
  @Test
  void servingForwardsTheConwayBytes() throws IOException {
    byte[] bare = resource("preprod-133883340.block.cbor");
    assertArrayEquals(bare, BlockView.canonicalBareBlock(bare));
  }

  /**
   * Size-derived ceilings, on a thread constructed the way production constructs threads ({@code
   * new Thread}, no stack-size argument, and no {@code -Xss} on the node tasks). A one-byte-per-level
   * array uses the whole size as depth. A native script costs three bytes per {@code script_all}
   * level, so it cannot reach depth 16 384 inside {@code maxTxSize}; the full-size script is the
   * bound that one can.
   */
  @Test
  void sizeDerivedNestingDecodesOnTheProductionStack() throws Exception {
    onProductionStack(
        () -> {
          skip(nestedArrays(16_384)); // maxTxSize bytes, one frame per byte
          skip(nestedArrays(90_112)); // maxBlockBodySize bytes
          byte[] script = scriptAllFilling(16_384);
          assertTrue(script.length <= 16_384, () -> script.length + " exceeds maxTxSize");
          byte[] witness = new byte[script.length + 6];
          witness[0] = (byte) 0xA1; // map of 1
          witness[1] = 0x01; // native scripts
          witness[2] = (byte) 0xD9; // tag 258
          witness[3] = 0x01;
          witness[4] = 0x02;
          witness[5] = (byte) 0x81; // one script
          System.arraycopy(script, 0, witness, 6, script.length);
          var decoded = ConwayTx.decodeWitnessSet(witness).nativeScripts().get(0).script();
          assertFalse(decoded.satisfied(Set.of(), OptionalLong.empty(), OptionalLong.empty()));
        });
  }

  private static void skip(byte[] cbor) {
    new CborReader(MemorySegment.ofArray(cbor)).skipValue();
  }

  /** {@code 0x81} repeated {@code bytes} times, closed by {@code 0x00}. Depth equals {@code bytes}. */
  private static byte[] nestedArrays(int bytes) {
    byte[] cbor = new byte[bytes + 1];
    java.util.Arrays.fill(cbor, 0, bytes, (byte) 0x81);
    cbor[bytes] = 0x00;
    return cbor;
  }

  /**
   * {@code script_all} chain, {@code 82 01 81} per level, closed by a pubkey script. The level count
   * is the most that fits in {@code maxBytes}.
   */
  private static byte[] scriptAllFilling(int maxBytes) {
    byte[] leaf = new byte[32];
    leaf[0] = (byte) 0x82;
    leaf[1] = 0x00;
    leaf[2] = 0x58;
    leaf[3] = 0x1c;
    int levels = (maxBytes - leaf.length) / 3;
    byte[] out = new byte[levels * 3 + leaf.length];
    for (int i = 0; i < levels; i++) {
      out[i * 3] = (byte) 0x82;
      out[i * 3 + 1] = 0x01;
      out[i * 3 + 2] = (byte) 0x81;
    }
    System.arraycopy(leaf, 0, out, levels * 3, leaf.length);
    return out;
  }

  /** Production threads are {@code new Thread(runnable)} with the JVM default stack. No {@code -Xss}. */
  private static void onProductionStack(Runnable body) throws Exception {
    AtomicReference<Throwable> failed = new AtomicReference<>();
    Thread thread = new Thread(() -> {
      try {
        body.run();
      } catch (Throwable t) {
        failed.set(t);
      }
    });
    thread.start();
    thread.join();
    if (failed.get() != null) {
      throw new AssertionError(failed.get());
    }
  }

  private static byte[] resource(String name) throws IOException {
    try (InputStream in = Regression_ws31_preprod_block_cbor_depth.class.getResourceAsStream(name)) {
      if (in == null) {
        throw new IOException("missing fixture " + name);
      }
      return in.readAllBytes();
    }
  }
}
