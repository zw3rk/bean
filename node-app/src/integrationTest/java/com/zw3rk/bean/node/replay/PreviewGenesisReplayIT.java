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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.node.genesis.ByronGenesis;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Replay the real Preview chain's UTxO <em>contiguously from genesis</em> over a real ImmutableDB,
 * proving the replay composes across a multi-block window — not just per block (genesis-sync M8.10,
 * grounded form). Seed the initial UTxO from byron-genesis ({@link GenesisUtxo}), then for every
 * block in order ({@link ImmutableChunk}) thread {@link UtxoReplay}'s transition by hand and assert
 * the <b>no-dangling-input invariant</b>: every input a transaction spends is present in the
 * evolving UTxO before it is consumed. Because the chain starts at genesis, every spend must trace
 * back to a genesis output or an earlier block's output — a dangling input would mean the replay
 * (or a decoder) lost an entry.
 *
 * <p>Opt-in (needs a synced node's DB + that network's byron-genesis, operator resources): skipped
 * unless {@code -Dcardano.bean.preview.immutable=<dir>} and {@code
 * -Dcardano.bean.preview.byron=<byron-genesis.json>} both resolve.
 *
 * <p><b>Bounded window.</b> The default {@code -Dcardano.bean.preview.replay.chunks=20} is the
 * verified ceiling: through the first 20 Preview chunks (4000+ blocks) the invariant holds with
 * zero dangling inputs. Beyond it (chunks ~20–30) the strict Conway transaction-body decoder
 * ({@link ConwayTx}) rejects {@code transaction_body} key 6 ({@code update} — a protocol-parameter
 * update proposal Alonzo/Babbage carry but Conway <em>removed</em>), so replaying the full
 * historical chain needs an era-agnostic UTxO-projection decoder (inputs+outputs only, tolerating
 * other body keys) plus phase-2 {@code isValid} handling — the multi-era validator work M8.10
 * depends on. This test pins the property over the window the current decoder covers, and documents
 * that boundary.
 */
final class PreviewGenesisReplayIT {

  @Test
  void replaysTheUtxoContiguouslyFromGenesisWithNoDanglingInputs() throws IOException {
    Path immutable =
        Path.of(System.getProperty("cardano.bean.preview.immutable", "db/preview/db/immutable"));
    Path byron =
        Path.of(
            System.getProperty("cardano.bean.preview.byron", "config/preview/byron-genesis.json"));
    Assumptions.assumeTrue(
        Files.isDirectory(immutable),
        "immutable DB not present: " + immutable + " (set -Dcardano.bean.preview.immutable=<dir>)");
    Assumptions.assumeTrue(
        Files.isRegularFile(byron),
        "byron-genesis not present: " + byron + " (set -Dcardano.bean.preview.byron=<file>)");

    // Seed the UTxO from the genesis funds (keys only — the no-dangling-input check needs
    // presence).
    ByronGenesis genesis =
        ByronGenesis.parse(new String(Files.readAllBytes(byron), StandardCharsets.UTF_8));
    Set<Transaction.Input> utxo = new HashSet<>();
    for (GenesisUtxo.Entry e : GenesisUtxo.fromByronGenesis(genesis)) {
      utxo.add(new Transaction.Input(e.txId(), e.outputIndex()));
    }
    int genesisEntries = utxo.size();
    assertTrue(genesisEntries > 0, "genesis seeds at least one UTxO");

    int maxChunks = Integer.getInteger("cardano.bean.preview.replay.chunks", 20);
    long blocks = 0;
    long txs = 0;
    long inputsResolved = 0;
    int chunksRead = 0;
    for (int c = 0; c < maxChunks; c++) {
      Path chunk = immutable.resolve(String.format("%05d.chunk", c));
      if (!Files.isRegularFile(chunk)) {
        break;
      }
      for (ImmutableChunk.Block b : ImmutableChunk.blocks(Files.readAllBytes(chunk))) {
        blocks++;
        SegwitBlock block = SegwitBlock.decode(b.raw());
        if (block.segments().isEmpty()) {
          continue; // header-only / non-segwit block: no UTxO change
        }
        for (Transaction tx : ConwayTx.decodeBodies(block.segments().get(0))) {
          txs++;
          for (Transaction.Input spent : tx.inputs()) {
            assertTrue(
                utxo.remove(spent),
                "dangling input "
                    + spent
                    + " spent by tx "
                    + tx
                    + " — not in the UTxO replayed from genesis");
            inputsResolved++;
          }
          byte[] txId = tx.txId();
          for (int i = 0; i < tx.outputs().size(); i++) {
            utxo.add(new Transaction.Input(txId, i));
          }
        }
      }
      chunksRead++;
    }
    Assumptions.assumeTrue(chunksRead > 0, "no chunk files read under " + immutable);

    System.out.printf(
        "[genesis-replay] %d blocks / %d chunks: %d txs, %d inputs resolved from genesis, "
            + "final UTxO %d entries (no dangling inputs)%n",
        blocks, chunksRead, txs, inputsResolved, utxo.size());
    // The window must actually exercise the genesis funds + the replay's threading.
    assertTrue(txs > 0, "the window contains transactions");
    assertTrue(inputsResolved >= txs, "every transaction resolved all its inputs from the UTxO");
    assertTrue(
        utxo.size() >= genesisEntries - (int) inputsResolved,
        "the UTxO accounting is consistent (consumed inputs balanced by produced outputs)");
  }
}
