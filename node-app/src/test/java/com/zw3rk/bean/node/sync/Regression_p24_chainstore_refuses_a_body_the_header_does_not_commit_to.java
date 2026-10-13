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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * P24: the from-genesis store refuses a block whose body does not hash to the header's {@code
 * block_body_hash}.
 *
 * <p>The rule is the BBODY check: {@code hashBlockBody body == bhash header} else {@code
 * InvalidBodyHashBBODY}. At the pin (cardano-ledger a8202cd7f3): {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Bbody.hs:288} (Conway re-wraps it, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Bbody.hs:235}); the relays' revision
 * (cardano-ledger-conway-1.22.1.0) checks it at {@code Shelley/Rules/Bbody.hs:240}. Same rule.
 *
 * <p>The store checked the chain link and the vkey witnesses only; neither binds the body to the
 * header, so a chunk with a replaced body was appended and the import reported success.
 */
final class Regression_p24_chainstore_refuses_a_body_the_header_does_not_commit_to {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);
  private static final byte[] GENESIS_MARKER = new byte[0];

  private static ChainStore store(ImmutableDb db) {
    return new ChainStore(new MultiEraReplay(2_000_000L), db);
  }

  private static byte[] wrongHash() {
    byte[] h = SyntheticConwayChain.emptyBodyHash();
    h[0] ^= 1;
    return h;
  }

  @Test
  void aConwayBlockWhoseHeaderCommitsToAnotherBodyIsRefused(@TempDir Path dir) {
    byte[] good = SyntheticConwayChain.block(0, 10, GENESIS_MARKER, 0x31, ISSUER, 3);
    byte[] bad =
        SyntheticConwayChain.blockCommitting(
            7, 1, 20, SyntheticConwayChain.hashOf(good), 0x32, ISSUER, 3, wrongHash());
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = store(db);
      ProtocolException halted =
          assertThrows(ProtocolException.class, () -> store.applyAndStore(List.of(good, bad)));
      assertTrue(
          halted.getMessage().contains("body"), "names the condition: " + halted.getMessage());
      assertEquals(0, db.size(), "the batch is refused as a whole");
    }
  }

  @Test
  void aBabbageBlockWhoseHeaderCommitsToAnotherBodyIsRefused(@TempDir Path dir) {
    byte[] bad =
        SyntheticConwayChain.blockCommitting(
            6, 0, 10, GENESIS_MARKER, 0x31, ISSUER, 3, wrongHash());
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = store(db);
      assertThrows(ProtocolException.class, () -> store.applyAndStore(List.of(bad)));
      assertEquals(0, db.size());
    }
  }

  @Test
  void blocksCommittingToTheirOwnBodyAreStored(@TempDir Path dir) {
    byte[] b0 = SyntheticConwayChain.block(0, 10, GENESIS_MARKER, 0x31, ISSUER, 3);
    byte[] b1 =
        SyntheticConwayChain.blockCommitting(
            6,
            1,
            20,
            SyntheticConwayChain.hashOf(b0),
            0x32,
            ISSUER,
            3,
            SyntheticConwayChain.emptyBodyHash());
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      store(db).applyAndStore(List.of(b0, b1));
      assertEquals(2, db.size());
    }
  }
}
