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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.TPraosHeader;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Overlay-leadership membership on real data (M8.2): Preview sets {@code decentralisationParam = 1}
 * at genesis, so every block is an overlay block whose issuer must be a federated genesis delegate.
 * Cross-check the real genesis Alonzo block's issuer cold key against the real shelley-genesis
 * delegate set.
 */
final class OverlayLeadershipTest {

  private static byte[] bytes(String path) throws IOException {
    try (InputStream in = OverlayLeadershipTest.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("fixture " + path + " not found");
      }
      return in.readAllBytes();
    }
  }

  private static ShelleyGenesis previewGenesis() throws IOException {
    return ShelleyGenesis.parse(
        new String(bytes("/genesis/preview-shelley-genesis.json"), StandardCharsets.UTF_8));
  }

  private static TPraosHeader genesisBlockHeader() throws IOException {
    var blocks = ImmutableChunk.blocks(bytes("/immutable/preview-alonzo-head.cbor"));
    return TPraosHeader.decode(SegwitBlock.decode(blocks.get(0).raw()).header());
  }

  @Test
  void genesisBlockIssuerIsARegisteredGenesisDelegate() throws IOException {
    // The real genesis block's issuer cold key hashes to one of the real genesis delegates (d = 1).
    assertTrue(
        OverlayLeadership.isRegisteredGenesisDelegate(
            genesisBlockHeader().issuerVkey(), previewGenesis()));
  }

  @Test
  void realIssuersMatchTheExactOverlaySchedule() throws IOException {
    // For each real chunk-0 block (epoch 0, d=1), the issuer must be EXACTLY the genesis delegate
    // the overlay schedule assigns to that slot — not merely some delegate. Grounds the full
    // classifyOverlaySlot arithmetic (ascInv spacing, position, sorted-gkeys rotation) on real
    // data.
    ShelleyGenesis g = previewGenesis();
    for (ImmutableChunk.Block raw :
        ImmutableChunk.blocks(bytes("/immutable/preview-alonzo-head.cbor"))) {
      TPraosHeader h = TPraosHeader.decode(SegwitBlock.decode(raw.raw()).header());
      Optional<String> scheduled = OverlayLeadership.expectedActiveOverlayDelegate(h.slot(), g);
      assertTrue(scheduled.isPresent(), "slot " + h.slot() + " is an active overlay slot");
      assertEquals(
          scheduled.get(),
          OverlayLeadership.issuerKeyHash(h.issuerVkey()),
          "issuer at slot " + h.slot() + " == the scheduled overlay delegate");
    }
  }

  @Test
  void aNonDelegateKeyIsRejected() throws IOException {
    // A 32-byte key that is not a genesis delegate must not pass the overlay membership check.
    byte[] notADelegate = new byte[32]; // all-zero vkey
    assertFalse(OverlayLeadership.isRegisteredGenesisDelegate(notADelegate, previewGenesis()));
  }
}
