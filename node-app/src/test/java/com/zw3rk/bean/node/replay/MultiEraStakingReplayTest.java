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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.TPraosHeader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.io.IOException;
import java.io.InputStream;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Increment 2 (keystone) of the from-genesis staking ledger
 * (lode/plan/staking-ledger-from-genesis.md): {@link MultiEraStakingReplay} folds Shelley→Conway
 * blocks into a {@link LedgerState} from an empty seed — proving a <b>non-Conway</b> block (Babbage,
 * Alonzo) is processed where the live-follow tracker's {@code isConway()} gate would skip it, with
 * the producer dispatched by consensus (Praos header for Babbage/Conway, TPraos header for
 * Shelley→Alonzo). The available fixtures cover Alonzo/Babbage/Conway; the Shelley/Allegra/Mary
 * path (same code, three-segment body) is exercised by the #47 Preprod IT (no pre-Alonzo fixture
 * here). Byron carries no stake and is deferred.
 */
final class MultiEraStakingReplayTest {

  private static byte[] fixture(String name) throws IOException {
    try (InputStream in =
        MultiEraStakingReplayTest.class.getResourceAsStream("/block/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture /block/" + name);
      }
      return in.readAllBytes();
    }
  }

  /** The Praos (Babbage/Conway) producer pool id — Blake2b-224 of the header's issuer vkey. */
  private static String praosIssuerPoolHex(byte[] rawBlock) {
    return HexFormat.of().formatHex(BlockHeader.issuerPoolId(SegwitBlock.decode(rawBlock).header()));
  }

  /** The TPraos (Alonzo) producer pool id — Blake2b-224 of the TPraos header's issuer vkey. */
  private static String tpraosIssuerPoolHex(byte[] rawBlock) {
    return HexFormat.of()
        .formatHex(Blake2b.hash224(TPraosHeader.decode(SegwitBlock.decode(rawBlock).header()).issuerVkey()));
  }

  // ---- positive: a Babbage block (non-Conway, Praos) is folded, not gated ----------------------

  @Test
  void foldsABabbageBlockRecordingItsProducer() throws IOException {
    byte[] raw = fixture("preview-babbage-block-invalid.cbor");
    LedgerState ls = new LedgerState();

    MultiEraStakingReplay.applyBlock(ls, raw);

    // The live tracker's isConway() gate would have skipped this Babbage block entirely; here the
    // block reaches the fold and its producing pool is counted toward the current epoch's tally.
    assertEquals(
        1L, ls.blocksThisEpochOf(praosIssuerPoolHex(raw)), "Babbage block's producer recorded");
  }

  // ---- positive: a Conway block still folds through the same driver ----------------------------

  @Test
  void foldsAConwayBlockThroughTheSameDriver() throws IOException {
    byte[] raw = fixture("preview-conway-block-txs.cbor");
    LedgerState ls = new LedgerState();

    MultiEraStakingReplay.applyBlock(ls, raw);

    assertEquals(
        1L, ls.blocksThisEpochOf(praosIssuerPoolHex(raw)), "Conway block's producer recorded");
  }

  // ---- positive: an Alonzo block (TPraos) folds, its producer read via the TPraos header ---------

  @Test
  void foldsAnAlonzoBlockViaTPraosIssuer() throws IOException {
    byte[] raw = fixture("preview-alonzo-block-txs.cbor"); // Alonzo = TPraos header, four-segment body
    LedgerState ls = new LedgerState();

    MultiEraStakingReplay.applyBlock(ls, raw);

    // Alonzo's producer is read from the TPraos header (issuer cold vkey → Blake2b-224), proving the
    // TPraos issuer dispatch; the block reaches the fold rather than being deferred.
    assertEquals(
        1L, ls.blocksThisEpochOf(tpraosIssuerPoolHex(raw)), "Alonzo block's producer recorded");
  }
}
