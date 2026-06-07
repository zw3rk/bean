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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The M2 deliverable: load a Conway snapshot, then validate blocks forward from
 * its point against a live Preview relay. We load the snapshot UTxO, intersect
 * chain-sync at the snapshot's point, and for each subsequent block check every
 * transaction's inputs exist in the UTxO and its vkey witnesses verify — then
 * apply it (spend inputs, add outputs). That the inputs resolve is itself proof
 * our MemPack UTxO decode is correct. Skipped without the snapshot / relay.
 */
final class PreviewForwardValidationIT {

  private static final String HOST =
      System.getProperty("preview.relay.host", "preview-node.play.dev.cardano.org");
  private static final int PORT = Integer.getInteger("preview.relay.port", 3001);
  private static final long PREVIEW_MAGIC = 2L;

  private static final long SNAPSHOT_SLOT = 55_900_798L;
  private static final String SNAPSHOT_HASH =
      "fa9a65c8e47415e16e1409b9876f62848f9838cfffb60172dcd980c425a7d26f";
  private static final String DEFAULT_TVAR =
      "/Users/angerman/Projects/iohk/cardano-bean/snapshots/preview/"
          + SNAPSHOT_SLOT
          + "."
          + SNAPSHOT_HASH
          + "/tables/tvar";

  @Test
  @Timeout(180)
  void validatesBlocksForwardFromSnapshot() {
    Path tvar = Path.of(System.getProperty("snapshot.tvar", DEFAULT_TVAR));
    Assumptions.assumeTrue(Files.isRegularFile(tvar), "snapshot tables/tvar not present: " + tvar);

    Set<Transaction.Input> utxo = SnapshotLoader.loadUtxoInputs(tvar);
    LedgerValidator validator = new LedgerValidator(utxo);
    System.out.println("[PreviewForwardValidationIT] loaded UTxO entries: " + validator.utxoSize());

    Mux mux;
    try {
      mux = Mux.connectTcp(HOST, PORT, 10_000);
    } catch (RuntimeException unreachable) {
      Assumptions.abort("Preview relay unreachable: " + unreachable.getMessage());
      return;
    }
    try {
      assertInstanceOf(
          HandshakeResult.Accepted.class,
          HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), PREVIEW_MAGIC));

      ChainSyncClient cs = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
      BlockFetchClient bf = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));

      // Intersect exactly at the snapshot's point, then position the cursor.
      Point snapshotPoint = Point.at(SNAPSHOT_SLOT, HexFormat.of().parseHex(SNAPSHOT_HASH));
      ChainSyncMessage.IntersectFound found =
          assertInstanceOf(
              ChainSyncMessage.IntersectFound.class,
              cs.findIntersect(List.of(snapshotPoint)),
              "relay should know the snapshot point");
      assertEquals(snapshotPoint, found.point());
      cs.requestNext(); // RollBackward to the snapshot point

      int blocksValidated = 0;
      int txsValidated = 0;
      for (int i = 0; i < 4; i++) {
        ChainSyncMessage update = cs.requestNext();
        if (!(update instanceof ChainSyncMessage.RollForward rollForward)) {
          continue;
        }
        BlockHeader header = BlockHeader.decode(rollForward.header());
        if (!header.isConway()) {
          continue;
        }
        Point point = Point.at(header.slot(), header.headerHash());
        BlockView block = BlockView.decode(bf.fetchRange(point, point).get(0));
        List<byte[]> segments = block.bodySegments();
        List<Transaction> txs = ConwayTx.decodeBodies(segments.get(0));
        List<WitnessSet> witnessSets = ConwayTx.decodeWitnessSets(segments.get(1));
        Set<Integer> invalid = ConwayTx.decodeInvalidTransactions(segments.get(3));

        for (int t = 0; t < txs.size(); t++) {
          if (invalid.contains(t)) {
            continue; // phase-2-failed: consumes collateral, not inputs (deferred)
          }
          WitnessSet ws = t < witnessSets.size() ? witnessSets.get(t) : new WitnessSet(List.of());
          validator.applyTransaction(txs.get(t), ws); // throws on a rule violation
          txsValidated++;
        }
        blocksValidated++;
      }

      System.out.println(
          "[PreviewForwardValidationIT] validated "
              + txsValidated
              + " tx(s) across "
              + blocksValidated
              + " block(s); UTxO now "
              + validator.utxoSize());
      assertTrue(blocksValidated >= 1, "should validate at least one forward block");
      assertTrue(txsValidated >= 1, "should validate at least one transaction forward");
    } finally {
      mux.close();
    }
  }
}
