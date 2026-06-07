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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.BlockForge;
import com.zw3rk.bean.ledger.conway.HeaderValidator;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.forge.PoolKeys;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Phase 3, the produce side: cardano-bean forges a block <em>as the devnet's pool1</em> — loading
 * the pool's KES/VRF/opcert/cold keys (cardano-cli's files) — and the forged header passes {@link
 * HeaderValidator} under the devnet's real epoch nonce, active-slot coefficient and KES period. So
 * cardano-bean produces a block signed by a pool the ledger knows, at a slot that pool legitimately
 * leads. Since Phase 2 showed our validator agrees with a stock node byte-for-byte, this is the
 * forged block a stock node should accept (the live serve/adopt is the final gate).
 *
 * <p>Needs the devnet keys ({@code scripts/devnet/setup.sh}) and the epoch nonce ({@code
 * -Ddevnet.epoch.nonce=<hex>} from {@code cardano-cli query protocol-state}); skipped otherwise.
 */
final class DevnetForgeAsPoolIT {

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // devnet shelley genesis
  private static final Ratio SIGMA = Ratio.of(1, 1); // pool1 holds all active stake
  private static final Ratio F = Ratio.of(1, 10); // devnet activeSlotsCoeff = 0.1

  private static Path pool1Keys() {
    Path here = Path.of(System.getProperty("user.dir"));
    for (Path base : new Path[] {here, here.getParent()}) {
      Path candidate = base.resolve("devnet/data/pools-keys/pool1");
      if (Files.isDirectory(candidate)) {
        return candidate;
      }
    }
    return here.resolve("devnet/data/pools-keys/pool1");
  }

  @Test
  void forgesABlockAsPool1ThatValidates() throws IOException {
    Path dir = pool1Keys();
    Assumptions.assumeTrue(
        Files.isDirectory(dir), "devnet keys absent — run scripts/devnet/setup.sh first");
    String nonceHex = System.getProperty("devnet.epoch.nonce");
    Assumptions.assumeTrue(
        nonceHex != null && !nonceHex.isBlank(),
        "set -Ddevnet.epoch.nonce=<epochNonce from `cardano-cli query protocol-state`>");
    byte[] nonce = HexFormat.of().parseHex(nonceHex.trim());

    PoolKeys keys = PoolKeys.loadFrom(dir);

    // Find a slot pool1 leads (same VRF + threshold rule the node uses), within KES period 0.
    long slot = -1;
    BlockForge.VrfCert cert = null;
    for (long s = 1; s <= 400; s++) {
      BlockForge.VrfCert c = BlockForge.evaluateVrf(s, nonce, keys.vrfSecretKey());
      if (BlockForge.isLeader(c, SIGMA, F)) {
        slot = s;
        cert = c;
        break;
      }
    }
    assertTrue(slot > 0, "pool1 should lead some slot in [1, 400]");

    byte[] bodies = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] wits = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] aux = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] invalid = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] bodyHash = BlockForge.bodyHash(bodies, wits, aux, invalid);
    int bodySize = bodies.length + wits.length + aux.length + invalid.length;

    byte[] headerBody =
        BlockForge.headerBody(
            1,
            slot,
            null, // genesis predecessor (HeaderValidator does not check chaining)
            keys.coldVerificationKey(),
            keys.vrfVerificationKey(),
            cert,
            bodySize,
            bodyHash,
            keys.opcert(),
            9, // Conway protocol major
            0);
    int kesKeyPeriod = (int) (slot / SLOTS_PER_KES_PERIOD - keys.opcert().kesPeriod());
    byte[] header = BlockForge.forgeHeader(headerBody, keys.kes(), kesKeyPeriod);

    assertTrue(
        HeaderValidator.verify(header, nonce, SIGMA, F, SLOTS_PER_KES_PERIOD),
        "a block forged with pool1's keys at a led slot passes full header validation");
  }
}
