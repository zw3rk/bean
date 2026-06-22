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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The full produce-and-diffuse cycle: forge a Conway block from the pool's KES / VRF / cold keys,
 * store it in the ChainDB, and have a peer sync it through the relay — following the chain
 * (ChainSync delivers the forged header) and fetching the block (BlockFetch delivers the forged
 * block). This is the SPO's block production end-to-end in our own code; a stock node accepting the
 * block (byte-exact interop) is the separate, externally-run devnet cross-check.
 */
final class ForgeDiffuseTest {

  private Mux clientMux;
  private Mux serverMux;

  @AfterEach
  void tearDown() {
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
  }

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  @Test
  @Timeout(20)
  void aPeerSyncsAForgedBlockFromTheRelay(@TempDir Path dir) throws IOException {
    // --- forge a block from the pool keys (empty body) ---
    Sum6Kes.SignKey kesKey = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kesKey);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);

    long slot = 5000;
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, bytes(4, 32), vrf.secretKey());
    byte[] bodies = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] wits = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] aux = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] invalid = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] bodyHash = BlockForge.bodyHash(bodies, wits, aux, invalid);
    int bodySize = bodies.length + wits.length + aux.length + invalid.length;
    byte[] headerBody =
        BlockForge.headerBody(
            0, // genesis-rooted: the peer rolls forward from origin to receive this first block
            slot,
            null,
            coldVkey,
            vrf.verificationKey(),
            cert,
            bodySize,
            bodyHash,
            opcert,
            10,
            0);
    byte[] header = BlockForge.forgeHeader(headerBody, kesKey, 0);
    byte[] block = BlockForge.assembleBlock(header, bodies, wits, aux, invalid);

    // --- store it in the ChainDB (ns8-tagged header for ChainSync, block for BlockFetch) ---
    byte[] blockHash = Blake2b.hash256(headerBody);
    byte[] ns8Header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(Era.CONWAY.telescopeIndex())
            .writeCborInCbor(header)
            .toByteArray();
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2);
    chainDb.addBlock(new ChainDb.Block(0, slot, blockHash, bytes(0, 32), ns8Header, block));

    // --- relay + a peer over loopback ---
    ChainDbChainReader reader = new ChainDbChainReader(chainDb);
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    Thread.ofVirtual()
        .start(
            new ChainSyncServer(serverMux.responderChannel(MiniProtocolId.CHAIN_SYNC), reader)
                ::run);
    Thread.ofVirtual()
        .start(
            new BlockFetchServer(serverMux.responderChannel(MiniProtocolId.BLOCK_FETCH), reader)
                ::run);

    // ChainSync: the peer follows the chain and receives our forged block's header.
    ChainSyncClient chainSync = new ChainSyncClient(clientMux.channel(MiniProtocolId.CHAIN_SYNC));
    assertInstanceOf(
        ChainSyncMessage.IntersectFound.class, chainSync.findIntersect(List.of(Point.ORIGIN)));
    assertInstanceOf(ChainSyncMessage.RollBackward.class, chainSync.requestNext());
    ChainSyncMessage.RollForward forward =
        assertInstanceOf(ChainSyncMessage.RollForward.class, chainSync.requestNext());
    assertArrayEquals(ns8Header, forward.header(), "the peer receives our forged block's header");

    // BlockFetch: the peer fetches our forged block.
    BlockFetchClient blockFetch =
        new BlockFetchClient(clientMux.channel(MiniProtocolId.BLOCK_FETCH));
    List<byte[]> fetched =
        blockFetch.fetchRange(Point.at(slot, blockHash), Point.at(slot, blockHash));
    assertEquals(1, fetched.size());
    assertArrayEquals(
        new CborWriter().writeCborInCbor(block).toByteArray(),
        fetched.get(0),
        "the peer fetches our exact forged block");
  }
}
