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

import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerDb;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * The M2 deliverable: load a Conway snapshot (protocol parameters + UTxO) and
 * validate blocks forward from its point against a live Preview relay. For each
 * subsequent block's transactions we enforce inputs-exist, the min-fee rule
 * (using the loaded PParams and the reconstructed tx size), and vkey-witness
 * validity, then apply them. Skipped without the snapshot / relay.
 *
 * <p>Live-network test. Opt-in: set {@code BEAN_IT_LIVE=1} (or {@code -Dcardano.bean.it.live=true},
 * or run {@code make integration-check-live}); otherwise it is skipped. With live mode on it is
 * skipped only if the endpoint is unreachable.
 */
@ExtendWith(LiveNetwork.class)
final class PreviewForwardValidationIT {

  private static final String HOST =
      System.getProperty("preview.relay.host", "preview-node.play.dev.cardano.org");
  private static final int PORT = Integer.getInteger("preview.relay.port", 3001);
  private static final long PREVIEW_MAGIC = 2L;

  private static final long SNAPSHOT_SLOT = 55_900_798L;
  private static final String SNAPSHOT_HASH =
      "fa9a65c8e47415e16e1409b9876f62848f9838cfffb60172dcd980c425a7d26f";
  // Override with -Dsnapshot.dir.default=/path/to/snapshot, or place the snapshot under the
  // SnapshotFixtures root (-Dbean.snapshot.dir / BEAN_SNAPSHOT_DIR, else ./snapshots).
  private static final String SNAPSHOT_DIR =
      System.getProperty(
          "snapshot.dir.default",
          SnapshotFixtures.path("preview/" + SNAPSHOT_SLOT + "." + SNAPSHOT_HASH));

  /** How many blocks to walk forward from the snapshot point. */
  private static final int FORWARD_BLOCKS = Integer.getInteger("forward.blocks", 256);

  @Test
  @Timeout(300)
  void validatesBlocksForwardFromSnapshot() throws IOException {
    Path tvar = Path.of(System.getProperty("snapshot.tvar", SNAPSHOT_DIR + "/tables/tvar"));
    Path state = Path.of(System.getProperty("snapshot.state", SNAPSHOT_DIR + "/state"));
    Assumptions.assumeTrue(
        Files.isRegularFile(tvar) && Files.isRegularFile(state), "snapshot not present");

    ProtocolParams pparams = SnapshotLoader.loadProtocolParams(Files.readAllBytes(state));
    Map<Transaction.Input, UtxoEntry> utxo = SnapshotLoader.loadUtxo(tvar);
    LedgerValidator validator = new LedgerValidator(utxo, pparams, /* testnet */ 0);
    // The LedgerDb shares the validator's UTxO map and records each block's diff
    // so the chain can be rolled back (Preview's security parameter k = 2160).
    LedgerPoint snapshotPointL =
        new LedgerPoint(SNAPSHOT_SLOT, HexFormat.of().parseHex(SNAPSHOT_HASH));
    LedgerDb ledgerDb = new LedgerDb(utxo, snapshotPointL, 2160);
    System.out.println(
        "[PreviewForwardValidationIT] PParams minFeeA="
            + pparams.minFeeA()
            + " minFeeB="
            + pparams.minFeeB()
            + " maxTxSize="
            + pparams.maxTxSize()
            + " coinsPerUtxoByte="
            + pparams.coinsPerUtxoByte()
            + "; UTxO entries="
            + validator.utxoSize());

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
      int certTxs = 0;
      int invalidTxs = 0;
      int multiAssetTxs = 0;
      LedgerPoint rollbackTarget = null; // a mid-walk point to roll back to at the end
      int sizeAtTarget = 0;
      // These are old (epoch-646) blocks, so the relay serves them immediately —
      // no waiting on new-block production.
      for (int i = 0; i < FORWARD_BLOCKS; i++) {
        ConwayBlockBody body;
        long slot;
        LedgerPoint lp;
        try {
          ChainSyncMessage update = cs.requestNext();
          if (!(update instanceof ChainSyncMessage.RollForward rollForward)) {
            continue;
          }
          BlockHeader header = BlockHeader.decode(rollForward.header());
          if (!header.isConway()) {
            continue;
          }
          slot = header.slot();
          lp = new LedgerPoint(slot, header.headerHash());
          Point point = Point.at(slot, header.headerHash());
          BlockView block = BlockView.decode(bf.fetchRange(point, point).get(0));
          body = ConwayBlockBody.decode(block.bodySegments());
        } catch (MuxException relayClosed) {
          // The relay drops a long single session that isn't servicing KeepAlive
          // (sustained sync is M1.9). Validate as far as we got this session.
          System.out.println(
              "[PreviewForwardValidationIT] relay closed after "
                  + blocksValidated
                  + " blocks: "
                  + relayClosed.getMessage());
          break;
        }
        validator.beginBlock(); // accumulate this block's net ledger diff
        for (ConwayBlockBody.BlockTransaction blockTx : body.transactions()) {
          // valid: inputs-exist + witnesses + value-conservation (incl. cert
          // deposits + assets) + min-fee + max-size + validity interval (at the
          // block slot); invalid (phase-2-failed): collateral consumed.
          validator.applyBlockTransaction(blockTx, slot);
          txsValidated++;
          if (!blockTx.valid()) {
            invalidTxs++;
          }
          if (!blockTx.tx().certificates().isEmpty()) {
            certTxs++;
          }
          if (blockTx.tx().outputs().stream().anyMatch(o -> o.value().hasMultiAsset())) {
            multiAssetTxs++;
          }
        }
        ledgerDb.commit(lp, validator.endBlock()); // record the block's diff (rollback-able)
        blocksValidated++;
        if (blocksValidated == 5) { // remember an early point to roll back to later
          rollbackTarget = lp;
          sizeAtTarget = ledgerDb.utxoSize();
        }
      }

      System.out.println(
          "[PreviewForwardValidationIT] validated "
              + txsValidated
              + " tx(s) across "
              + blocksValidated
              + " block(s) [inputs-exist + value-conservation(ADA+assets) + min-fee"
              + " + max-size + min-utxo + network + validity + witnesses]; "
              + certTxs
              + " carried certificates; "
              + multiAssetTxs
              + " carried multi-assets; "
              + invalidTxs
              + " were phase-2-failed (collateral); UTxO now "
              + validator.utxoSize());
      assertTrue(blocksValidated >= 1, "should validate at least one forward block");
      assertTrue(txsValidated >= 1, "should validate at least one transaction forward");

      // Exercise rollback over real block diffs: undo back to the mid-walk point
      // and confirm the UTxO is reconstructed (these stable blocks never trigger a
      // relay-driven rollback, so we drive it).
      if (rollbackTarget != null && !rollbackTarget.equals(ledgerDb.tip())) {
        ledgerDb.rollbackTo(rollbackTarget);
        assertEquals(
            sizeAtTarget, ledgerDb.utxoSize(), "rollback must reconstruct the UTxO at the target");
        System.out.println(
            "[PreviewForwardValidationIT] rolled back to " + rollbackTarget + "; UTxO restored to " + sizeAtTarget);
      }
    } finally {
      mux.close();
    }
  }
}
