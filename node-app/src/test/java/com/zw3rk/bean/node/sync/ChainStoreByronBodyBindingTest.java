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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * AD75: the from-genesis store binds a Byron main block's body to its header's body proof (tx /
 * delegation / update; upstream {@code validateHeaderMatchesBody}, cardano-ledger {@code
 * Cardano/Chain/Block/Validation.hs:307-326}). Before, one peer could serve a genuine header with a
 * substituted body: the header hash, hence the chain link, is unchanged, and the store kept the
 * body, which poisoned the settled store and wedged the from-genesis sync.
 */
final class ChainStoreByronBodyBindingTest {

  private static final byte[] BYRON_GENESIS_HASH = SyntheticConwayChain.filled(32, 0x5F);
  private static final String BLOCKS = "../ledger-byron/src/test/resources/byron/";

  private static ChainStore store(ImmutableDb db) {
    return new ChainStore(new MultiEraReplay(2_000_000L), db);
  }

  /** {@code [header, body]} raw items of an on-disk {@code [1, [header, body, extra]]} block. */
  private static byte[][] headerAndBody(byte[] block) {
    CborReader r = new CborReader(MemorySegment.ofArray(block));
    r.readArrayHeader();
    r.readUInt();
    CborReader ir = new CborReader(r.readRawItem());
    ir.readArrayHeader();
    byte[] header = ir.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    byte[] body = ir.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    return new byte[][] {header, body};
  }

  // (+) real chain data: the proof reconstruction (Merkle root, witnesses hash, payload hashes)
  // agrees with what the chain's own headers commit to, for blocks with 0, 1 and several txs.
  @ParameterizedTest
  @ValueSource(
      strings = {
        "mainnet-byron-block-1tx.cbor",
        "mainnet-byron-block-multitx.cbor",
        "preprod-byron-block-1.cbor",
        "preprod-byron-block-2.cbor",
        "preprod-byron-block-3.cbor",
        "preprod-byron-block-4.cbor"
      })
  void ad75_realByronBlocksMatchTheirBodyProof(String file) throws IOException {
    byte[] block = Files.readAllBytes(Path.of(BLOCKS + file));
    byte[][] hb = headerAndBody(block);
    assertTrue(ByronBodyProof.matches(hb[0], hb[1]), file + " must match its own body proof");
  }

  // (-) a real block with a transaction byte changed, or the update payload replaced, no longer
  // matches (the tx Merkle root / the payload hash differ).
  @Test
  void ad75_aTamperedRealBodyDoesNotMatch() throws IOException {
    byte[] block = Files.readAllBytes(Path.of(BLOCKS + "mainnet-byron-block-multitx.cbor"));
    byte[][] hb = headerAndBody(block);
    byte[] body = hb[1].clone();
    body[body.length / 2] ^= 0x01; // inside the tx payload (the bulk of this block)
    boolean matches;
    try {
      matches = ByronBodyProof.matches(hb[0], body);
    } catch (RuntimeException unreadable) {
      matches = false; // a body that no longer parses is refused too
    }
    assertFalse(matches, "a changed body must not match the header's proof");
  }

  // (+) the genuine synthetic run is stored.
  @Test
  void ad75_aGenuineByronBodyIsStored(@TempDir Path dir) {
    byte[] ebb = SyntheticByronChain.boundary(0, BYRON_GENESIS_HASH);
    byte[] main = SyntheticByronChain.main(0, 0, SyntheticByronChain.hashOf(ebb));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      store(db).applyAndStore(List.of(ebb, main));
      assertEquals(2, db.size());
      assertArrayEquals(SyntheticByronChain.hashOf(main), db.tip().orElseThrow().hash());
    }
  }

  // (-) regression AD75: a genuine header over a substituted body keeps its hash and chain link,
  // but is refused before anything is stored.
  @Test
  void ad75_aBodySubstitutedUnderAGenuineHeaderIsRefused(@TempDir Path dir) {
    byte[] ebb = SyntheticByronChain.boundary(0, BYRON_GENESIS_HASH);
    byte[] genuine = SyntheticByronChain.main(0, 0, SyntheticByronChain.hashOf(ebb));
    byte[] swapped =
        Regression_x30_peer_tool_refuses_a_byron_body_swapped_under_its_header.mainWithAnotherBody(
            0, 0, SyntheticByronChain.hashOf(ebb));
    assertArrayEquals(
        SyntheticByronChain.hashOf(genuine),
        SyntheticByronChain.hashOf(swapped),
        "same header, same hash, same chain link");
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ProtocolException refused =
          assertThrows(
              ProtocolException.class, () -> store(db).applyAndStore(List.of(ebb, swapped)));
      assertTrue(refused.getMessage().contains("body proof"), refused.getMessage());
      assertEquals(0, db.size(), "the batch is refused as a whole");
    }
  }
}
