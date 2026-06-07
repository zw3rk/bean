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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.crypto.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.node.relay.RelayServer;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Optional;

/**
 * The M3.5 cross-check driver: forge a genesis-successor block <em>as a real pool</em> (keys loaded
 * from cardano-cli files via {@link PoolKeys}) and serve it over Node-to-Node, so a stock
 * cardano-node — run as a relay peering with us — can sync, validate and adopt it. That adoption is
 * the acceptance gate: byte-exact interop of our KES signature, VRF cert, header_body and leader
 * election against the real ledger.
 *
 * <p>Args: {@code <pool-keys-dir> <epoch-nonce-hex> [port] [testnet-magic] [activeSlotsCoeff-den]}.
 * The epoch nonce is the genesis epoch's (from {@code cardano-cli query protocol-state}); a fresh
 * relay node on the same genesis computes the same nonce. Forges block 0 (prev_hash null, the
 * genesis successor) at the first slot the pool leads, then serves it and blocks.
 */
public final class ForgeServeMain {

  private ForgeServeMain() {}

  public static void main(String[] args) throws Exception {
    if (args.length < 2) {
      System.err.println(
          "usage: ForgeServeMain <pool-keys-dir> <epoch-nonce-hex> [port=4001] [magic=42]"
              + " [f-den=10]");
      System.exit(2);
    }
    Path poolDir = Path.of(args[0]);
    byte[] epochNonce = HexFormat.of().parseHex(args[1].trim());
    int port = args.length > 2 ? Integer.parseInt(args[2]) : 4001;
    long magic = args.length > 3 ? Long.parseLong(args[3]) : 42L;
    Ratio f = Ratio.of(1, args.length > 4 ? Long.parseLong(args[4]) : 10);
    Ratio sigma = Ratio.of(1, 1); // the sole pool holds all active stake
    long slotsPerKesPeriod = 129_600;

    PoolKeys keys = PoolKeys.loadFrom(poolDir);
    SodiumVrf.KeyPair vrf = new SodiumVrf.KeyPair(keys.vrfVerificationKey(), keys.vrfSecretKey());

    Path dbDir = Files.createTempDirectory("cardano-bean-forge-serve");
    ChainDb chainDb = new ChainDb(new ImmutableDb(dbDir.resolve("immutable")), 2160);
    ForgeLoop loop =
        new ForgeLoop(
            chainDb,
            vrf,
            keys.coldVerificationKey(),
            keys.opcert(),
            keys.kes(),
            slotsPerKesPeriod,
            9,
            0);

    // Forge block 0 at the first slot the pool leads (an empty ChainDB ⇒ prev_hash null, blockNo
    // 0).
    ForgeLoop.Forged forged = null;
    for (long slot = 1; slot <= 5000 && forged == null; slot++) {
      Optional<ForgeLoop.Forged> r = loop.forgeSlot(slot, epochNonce, sigma, f);
      if (r.isPresent()) {
        forged = r.get();
      }
    }
    if (forged == null) {
      System.err.println("pool did not lead any slot in [1, 5000] — check sigma/f/nonce");
      System.exit(1);
    }
    System.out.printf(
        "forged block %d at slot %d, hash %s%n",
        forged.blockNo(), forged.slot(), HexFormat.of().formatHex(forged.hash()));

    try (RelayServer relay = new RelayServer(port, magic, new ChainDbChainReader(chainDb))) {
      relay.start();
      System.out.printf(
          "relay serving on port %d (magic %d) — peer a cardano-node here%n", port, magic);
      Thread.currentThread().join(); // serve until killed
    }
  }
}
