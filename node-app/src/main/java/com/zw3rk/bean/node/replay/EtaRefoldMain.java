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

import com.zw3rk.bean.consensus.TPraosVrf;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.EpochSchedule;
import com.zw3rk.bean.node.FromGenesisEpochNonce;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Optional;

/**
 * Offline epoch-nonce (η) refold over a <b>copy</b> of a from-genesis ChainDb — the RCA harness for
 * the leios epoch-17 η divergence (0/187 adopted since the 16→17 boundary).
 *
 * <p>Drives the <em>production</em> from-genesis η engine ({@link FromGenesisEpochNonce#applyBlock}
 * — the exact decode + idempotency guard + {@code GenesisVrfReplay} fold the live producer forges
 * with) over the settled canonical chain, block by block in chain order, and prints η at every
 * epoch transition. Because the on-disk chain is the network-canonical chain (the live follow
 * converged onto it; every orphaned own-branch was reorged out by {@code ChainDb.switchToFork}),
 * the refolded per-epoch η values are the <b>network's</b> η values — so comparing them with the η
 * the running node logged (its leadership-inputs print) proves or refutes a live-fold divergence
 * without an external oracle.
 *
 * <p>Usage: {@code gradle :node-app:etaRefold -PetaRefoldArgs="--immutable <dir>
 * --shelley-genesis <file>"} — both paths must point at a COPY, never the live node's db.
 */
public final class EtaRefoldMain {

  private EtaRefoldMain() {}

  public static void main(String[] args) throws Exception {
    Path immutableDir = null;
    Path genesisFile = null;
    for (int i = 0; i < args.length - 1; i++) {
      switch (args[i]) {
        case "--immutable" -> immutableDir = Path.of(args[++i]);
        case "--shelley-genesis" -> genesisFile = Path.of(args[++i]);
        default -> {}
      }
    }
    if (immutableDir == null || genesisFile == null) {
      System.err.println("usage: EtaRefoldMain --immutable <dir> --shelley-genesis <file>");
      System.exit(2);
    }

    byte[] genesisBytes = Files.readAllBytes(genesisFile);
    ShelleyGenesis sg = ShelleyGenesis.parse(new String(genesisBytes, java.nio.charset.StandardCharsets.UTF_8));
    byte[] eta0 = TPraosVrf.initialNonce(genesisBytes);
    System.out.printf(
        "η-refold: η₀=%s epochLength=%d k=%d f=%s%n",
        HexFormat.of().formatHex(eta0), sg.epochLength(), sg.securityParam(), sg.activeSlotsCoeff());

    // Open the chain copy read-only-in-spirit (the ImmutableDb constructor only reads existing
    // segments; k matches FullNodeMain.SECURITY_PARAM_K).
    ChainDb chainDb = new ChainDb(new ImmutableDb(immutableDir), 2160);
    System.out.printf(
        "chain copy: %d block(s), tip %s%n",
        chainDb.size(),
        chainDb
            .tip()
            .map(t -> "slot " + t.slotNo() + " block " + t.blockNo() + " hash "
                + HexFormat.of().formatHex(t.hash()))
            .orElse("(empty)"));

    // The production η engine, seeded exactly like FullNodeMain #119 (tip supplier irrelevant for
    // the fold — it only feeds networkTipSlot()).
    FromGenesisEpochNonce fge =
        new FromGenesisEpochNonce(
            eta0,
            EpochSchedule.fromGenesis(sg.epochLength()),
            sg.securityParam(),
            sg.activeSlotsCoeff(),
            () -> -1L);

    // Fold every block in chain order (the same walk FromGenesisEpochNonce.rebuild does), printing
    // η at each epoch transition — the value the producer would forge that epoch with.
    long epoch = fge.currentEpoch();
    long folded = 0;
    Optional<StoredBlock> cursor = chainDb.next(null);
    while (cursor.isPresent()) {
      StoredBlock b = cursor.get();
      fge.applyBlock(new LedgerPoint(b.slotNo(), b.hash()), b.body());
      folded++;
      long nowEpoch = fge.currentEpoch();
      if (nowEpoch != epoch) {
        // The tick to nowEpoch happened while applying this block: forEpoch(nowEpoch) is the epoch
        // nonce η in force for it — the network η for that epoch on this (canonical) chain.
        System.out.printf(
            "epoch %d → η=%s (first block: slot %d, block %d)%n",
            nowEpoch,
            HexFormat.of().formatHex(fge.forEpoch(nowEpoch)),
            b.slotNo(),
            b.blockNo());
        epoch = nowEpoch;
      }
      cursor = chainDb.atNumber(b.blockNo() + 1);
    }
    System.out.printf(
        "folded %d block(s); final epoch %d η=%s; next-epoch η frozen=%s%n",
        folded,
        fge.currentEpoch(),
        HexFormat.of().formatHex(fge.forEpoch(fge.currentEpoch())),
        fge.forEpoch(fge.currentEpoch() + 1) != null ? "yes" : "no");
  }
}
