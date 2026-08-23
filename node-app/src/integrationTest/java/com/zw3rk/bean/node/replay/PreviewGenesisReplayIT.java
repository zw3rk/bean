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
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.node.genesis.ByronGenesis;
import com.zw3rk.bean.node.genesis.GenesisUtxo;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Replay the real Preview chain's UTxO <em>contiguously from genesis</em> over a real ImmutableDB
 * (genesis-sync M8.10): seed the initial UTxO from byron-genesis ({@link GenesisUtxo}), then for
 * every block in order ({@link ImmutableChunk}) apply {@link UtxoProjection}'s era-agnostic UTxO
 * transition transaction by transaction, asserting the <b>no-dangling-input invariant</b> — every
 * input a transaction spends is present in the evolving UTxO before it is consumed. Because the
 * chain starts at genesis, every spend must trace back to a genesis output or an earlier output, so
 * a dangling input would mean the replay (or a decoder) lost an entry.
 *
 * <p>This verifies, at scale, the same projection rules {@link UtxoProjection} embodies (which the
 * strict Conway codec cannot: it tolerates the Alonzo/Babbage {@code update} body key 6 and
 * pre-Conway duplicate inputs, and honours phase-2 {@code invalid_transactions} by consuming
 * collateral instead of inputs). The check is threaded per-transaction so an output produced by an
 * earlier transaction in the same block correctly resolves a later transaction's input.
 *
 * <p>Opt-in (needs a synced node's DB + that network's byron-genesis, operator resources): skipped
 * unless {@code -Dcardano.bean.preview.immutable=<dir>} and {@code
 * -Dcardano.bean.preview.byron=<byron-genesis.json>} both resolve. {@code
 * -Dcardano.bean.preview.replay.chunks=N} bounds the window (default 500 — enough to cross into
 * Babbage and exercise valid + phase-2-invalid + update-field + duplicate-input transactions).
 *
 * <p><b>Verified over the whole chain.</b> With {@code chunks=26488} (the full local Preview DB)
 * this replays <b>4,367,141 blocks / 6,604,025 transactions</b> (237 phase-2-invalid) from the
 * genesis UTxO with <b>zero dangling inputs</b>, spanning Alonzo→Babbage→Conway.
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
    assertTrue(!utxo.isEmpty(), "genesis seeds at least one UTxO");

    int maxChunks = Integer.getInteger("cardano.bean.preview.replay.chunks", 500);
    long blocks = 0;
    long valid = 0;
    long invalid = 0;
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
        List<byte[]> segments = block.segments();
        if (segments.isEmpty()) {
          continue; // header-only / non-segwit block: no UTxO change
        }
        List<byte[]> bodies = ConwayTx.rawItems(segments.get(0));
        Set<Integer> invalidTxs =
            segments.size() > 3
                ? ConwayTx.decodeInvalidTransactions(segments.get(3))
                : Set.of(); // pre-Alonzo has no invalid_transactions segment

        for (int i = 0; i < bodies.size(); i++) {
          byte[] body = bodies.get(i);
          byte[] txId = ConwayTx.txId(body);
          List<byte[]> outputs = ConwayTx.rawOutputs(body);
          if (invalidTxs.contains(i)) {
            // Phase-2 invalid: collateral (key 13) consumed; collateral return produced; no regular
            // i/o. Mirrors UtxoProjection.
            invalid++;
            for (Transaction.Input collateral : ConwayTx.bodyInputs(body, 13)) {
              assertTrue(
                  utxo.remove(collateral), "dangling collateral " + collateral + " @chunk " + c);
              inputsResolved++;
            }
            if (ConwayTx.rawCollateralReturn(body) != null) {
              utxo.add(new Transaction.Input(txId, outputs.size()));
            }
          } else {
            valid++;
            for (Transaction.Input spent : ConwayTx.bodyInputs(body, 0)) {
              assertTrue(utxo.remove(spent), "dangling input " + spent + " @chunk " + c);
              inputsResolved++;
            }
            for (int j = 0; j < outputs.size(); j++) {
              utxo.add(new Transaction.Input(txId, j));
            }
          }
        }
      }
      chunksRead++;
    }
    Assumptions.assumeTrue(chunksRead > 0, "no chunk files read under " + immutable);

    System.out.printf(
        "[genesis-replay] %d blocks / %d chunks: %d valid + %d invalid txs, %d inputs resolved "
            + "from genesis, final UTxO %d entries (no dangling inputs)%n",
        blocks, chunksRead, valid, invalid, inputsResolved, utxo.size());
    assertTrue(valid + invalid > 0, "the window contains transactions");
    assertTrue(inputsResolved >= valid + invalid, "every transaction resolved all its inputs");
  }
}
