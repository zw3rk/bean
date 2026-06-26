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
package com.zw3rk.bean.network.protocols.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.era.Era;
import java.io.IOException;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression for task #89 — the asymmetric BlockFetch decode error "expected major type 4 but found
 * major type 6" on the dev2bean magic-42 mutual mesh.
 *
 * <p><b>Mechanism.</b> A block fetched over BlockFetch ({@code MsgBlock = [4, #6.24(cardanoBlock)]})
 * arrives as the <em>tag-24-wrapped</em> item {@code #6.24(cardanoBlock)}. A follower used to store
 * those fetched bytes <em>verbatim</em> as the block's body. When that follower then re-served the
 * same block as a relay, {@link
 * com.zw3rk.bean.network.protocols.blockfetch.BlockFetch#block(byte[])} added a second tag-24,
 * putting {@code #6.24( #6.24(cardanoBlock) )} on the wire. A downstream fetcher unwraps the
 * BlockFetch wrapper once and is then left looking at the inner {@code #6.24(...)} — a CBOR tag
 * (major type 6) — where it expects the bare {@code cardanoBlock} array (major type 4). Hence the
 * error, and the <b>asymmetry</b>: a block fetched directly from its <em>forger</em> (which stores
 * the bare {@code cardanoBlock}) decodes fine; the same block fetched from a <em>relay that followed
 * it</em> is double-wrapped and fails.
 *
 * <p><b>Fix.</b> {@link BlockView#unwrapFetchedBlock(byte[])} strips the single BlockFetch wrapper
 * before storage, so a followed block is stored in the same bare form the forge path stores — and
 * re-serving it adds back exactly one wrapper.
 *
 * <p>The round-trip is driven through the real {@link BlockFetchServer}/{@link BlockFetchClient} over
 * two muxes wired back-to-back (the production serve+fetch path), so the test exercises the actual
 * wire framing, not a hand-rolled approximation.
 */
final class Regression_89_blockfetch_reserved_double_wrap {

  private final List<Mux> muxes = new ArrayList<>();

  @AfterEach
  void tearDown() {
    muxes.forEach(Mux::close);
  }

  /** A real bare Dijkstra ranking block ({@code [8, [header, …segments]]}) — the form a forger stores. */
  private static byte[] bareCardanoBlock() throws IOException {
    try (InputStream in =
        Regression_89_blockfetch_reserved_double_wrap.class.getResourceAsStream(
            "/leios/rb-81117-dijkstra.cbor")) {
      if (in == null) {
        throw new IllegalStateException("missing test resource /leios/rb-81117-dijkstra.cbor");
      }
      return in.readAllBytes();
    }
  }

  /** Fetch the single block at {@code chain}'s only point through the real server+client over a mux. */
  private byte[] fetchOne(ChainReader chain) throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    Mux clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    Mux serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    muxes.add(clientMux);
    muxes.add(serverMux);
    clientMux.start();
    serverMux.start();
    Thread.ofVirtual()
        .start(
            new BlockFetchServer(serverMux.responderChannel(MiniProtocolId.BLOCK_FETCH), chain)
                ::run);
    BlockFetchClient client = new BlockFetchClient(clientMux.channel(MiniProtocolId.BLOCK_FETCH));
    Point p = chain.tip().point();
    List<byte[]> blocks = client.fetchRange(p, p);
    assertEquals(1, blocks.size(), "the relay serves the one block it holds");
    return blocks.get(0);
  }

  /**
   * The end-to-end hazard: forger → relay (follows + stores) → downstream fetches. With the fix, the
   * downstream block decodes to the original bare {@code cardanoBlock}. Before the fix the second
   * fetch is double-wrapped and {@link BlockView#decode} throws major-type 4-vs-6.
   */
  @Test
  @Timeout(20)
  void relayReservesAFollowedBlockWithoutDoubleWrapping() throws IOException {
    byte[] bare = bareCardanoBlock();
    assertEquals(4, majorType(bare), "a bare cardanoBlock is an array (major type 4)");

    // Hop 1: the forger holds the bare cardanoBlock; the relay follows it. The fetched bytes carry
    // BlockFetch's #6.24(...) wrapper; the follow path stores the UNWRAPPED (bare) form.
    byte[] fetchedByRelay = fetchOne(new SingleBlockChain(bare));
    assertEquals(6, majorType(fetchedByRelay), "BlockFetch delivers #6.24(...) — a tag (major 6)");
    byte[] stored = BlockView.unwrapFetchedBlock(fetchedByRelay);
    assertArrayEquals(bare, stored, "the relay must store the BARE block, not the wrapped fetch bytes");

    // Hop 2: the relay re-serves what it stored; a downstream peer fetches it and decodes it.
    byte[] fetchedDownstream = fetchOne(new SingleBlockChain(stored));
    BlockView view = BlockView.decode(fetchedDownstream); // must NOT throw major 4-vs-6
    assertEquals(Era.DIJKSTRA, view.era().orElseThrow(), "the re-served block is the same Dijkstra RB");
    assertArrayEquals(
        view.header().bodyHash(),
        view.computedBodyHash(),
        "the re-served block's body hash still binds its segments");
  }

  /**
   * Negative case — the exact pre-fix failure: storing the fetched (tag-24-wrapped) bytes verbatim
   * and re-serving them yields {@code #6.24( #6.24(cardanoBlock) )}; unwrapping once leaves a tag
   * where the array is expected, so {@link BlockView#decode} fails with major 4-vs-6.
   */
  @Test
  @Timeout(20)
  void storingTheWrappedFetchBytesVerbatimDoubleWrapsAndFailsToDecode() throws IOException {
    byte[] bare = bareCardanoBlock();

    // The buggy behaviour: store the fetched #6.24(bare) bytes verbatim (no unwrap).
    byte[] fetchedByRelay = fetchOne(new SingleBlockChain(bare));
    byte[] storedWrapped = fetchedByRelay; // the bug: keep BlockFetch's wrapper in the store

    // Re-serve it: BlockFetch adds a SECOND wrapper -> #6.24(#6.24(bare)).
    byte[] fetchedDownstream = fetchOne(new SingleBlockChain(storedWrapped));

    // Unwrapping the BlockFetch wrapper once leaves the inner #6.24(...) (a tag) — the desync.
    byte[] onceUnwrapped = BlockView.unwrapFetchedBlock(fetchedDownstream);
    assertEquals(6, majorType(onceUnwrapped), "double-wrapped: inner is still a tag (major 6)");
    assertNotEquals(
        majorType(bare),
        majorType(onceUnwrapped),
        "a single unwrap of the double-wrapped block does not reach the cardanoBlock array");

    CborException thrown =
        assertThrows(CborException.class, () -> BlockView.decode(fetchedDownstream));
    assertTrue(
        thrown.getMessage().contains("major type 4") && thrown.getMessage().contains("major type 6"),
        "the desync surfaces as 'expected major type 4 but found major type 6': "
            + thrown.getMessage());
  }

  /** {@link BlockView#unwrapFetchedBlock} must be idempotent — a bare block passes through unchanged. */
  @Test
  void unwrapIsIdempotentOnABareBlock() throws IOException {
    byte[] bare = bareCardanoBlock();
    assertArrayEquals(bare, BlockView.unwrapFetchedBlock(bare), "a bare block is left as-is");
    // A small synthetic bare array too, to pin the major-type check independent of the golden.
    byte[] tinyArray = new CborWriter().writeArrayHeader(2).writeUInt(8).writeUInt(0).toByteArray();
    assertArrayEquals(tinyArray, BlockView.unwrapFetchedBlock(tinyArray));
  }

  private static int majorType(byte[] cbor) {
    return (cbor[0] & 0xFF) >>> 5;
  }

  /** A {@link ChainReader} serving exactly one block at slot 81117 (the golden RB's slot). */
  private static final class SingleBlockChain implements ChainReader {
    private static final long SLOT = 81117L;
    private final byte[] body;
    private final Point point;

    SingleBlockChain(byte[] body) {
      this.body = body.clone();
      byte[] hash = new byte[32];
      hash[31] = 1;
      this.point = Point.at(SLOT, hash);
    }

    @Override
    public Tip tip() {
      return new Tip(point, 81117);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> candidates) {
      return candidates.contains(point) ? Optional.of(point) : Optional.empty();
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      return Optional.empty(); // a one-block chain: nothing after the only block
    }

    @Override
    public Optional<byte[]> block(Point p) {
      return p.equals(point) ? Optional.of(body) : Optional.empty();
    }
  }
}
