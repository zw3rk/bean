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

import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.HexFormat;

/**
 * The staking-ledger state-transition of the from-genesis replay (the keystone of
 * lode/plan/staking-ledger-from-genesis.md, task #40): fold a block's transactions into a {@link
 * LedgerState} — the per-credential UTxO stake (inputs/outputs), the stake/delegation/pool
 * certificates, and the block's producing pool (the per-epoch block tally that feeds rewards).
 *
 * <p>This is the multi-era counterpart of the live-follow driver {@code LedgerStateTracker} (whose
 * {@code applyBlock} this mirrors), kept <b>separate</b> so the consensus-critical live path is
 * untouched. Unlike that path it does not maintain a reorg/undo journal (a from-genesis replay is
 * monotonic) and it does not run epoch boundaries here — the reward + snapshot tick is layered next
 * (task #42/#43), once the pre-Conway {@code d}-parameter/overlay era-gating is in.
 *
 * <p><b>Era scope (this increment):</b> the <b>Praos</b> eras — Babbage and Conway — whose block
 * envelope, {@code invalid_transactions} segment, and tx value-domain are Conway-compatible, so the
 * existing {@link BlockHeader#issuerPoolId} (Praos), {@link ConwayBlockBody}, and {@link
 * ConwayTx#decodeBody} apply unchanged. The <b>TPraos</b> eras (Shelley/Allegra/Mary/Alonzo,
 * protocol major &lt; 7) need a {@code TPraosHeader} issuer dispatch and the pre-Alonzo body /
 * pre-Conway value domain; they are explicitly deferred and rejected loudly here, so the next
 * increment's failing test points exactly at the boundary.
 *
 * <p>Operates on the caller's <b>mutable</b> {@link LedgerState} (the documented exception to the
 * immutable default, for replay throughput).
 */
public final class MultiEraStakingReplay {

  private static final HexFormat HEX = HexFormat.of();

  /** Praos was introduced at Babbage (protocol major 7); earlier eras run TPraos. */
  private static final int FIRST_PRAOS_MAJOR = 7;

  private MultiEraStakingReplay() {}

  /**
   * Fold one Praos-era (Babbage/Conway) block into {@code ls}: record its producer, then apply each
   * valid transaction's UTxO/stake flow, fees, and stake-side certificates. A header-only block
   * (no transactions) records only the producer.
   *
   * @throws UnsupportedOperationException for a TPraos or Byron era (deferred — see class doc), or
   *     for an unrecognised block arm.
   */
  public static void applyBlock(LedgerState ls, byte[] rawBlock) {
    SegwitBlock block = SegwitBlock.decode(rawBlock);
    Era era =
        block
            .era()
            .orElseThrow(
                () ->
                    new UnsupportedOperationException(
                        "unrecognised block arm " + block.blockArm()));
    if (era.protocolMajorLow() < FIRST_PRAOS_MAJOR) {
      throw new UnsupportedOperationException(
          "from-genesis staking replay: TPraos/Byron era deferred ("
              + era.displayName()
              + ", protocol major "
              + era.protocolMajorLow()
              + "); only the Praos eras (Babbage/Conway) are supported in this increment");
    }
    // Pre-Conway value domain (arm < 7: pruned zero assets, deduped set inputs, the dropped `update`
    // field). Babbage (arm 6) is preConway for the tx codec even though it is a Praos era.
    boolean preConway = block.blockArm() < 7;

    // Count this block toward its producer's per-epoch tally (nesBcur). The producer's pool id is
    // hash224(issuer cold vkey); the Praos header decode (Babbage reuses Conway's) yields it.
    ls.recordBlock(HEX.formatHex(BlockHeader.issuerPoolId(block.header())));

    ConwayBlockBody body = ConwayBlockBody.decode(block.segments());
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      if (bt.valid()) {
        applyTxBody(ls, bt.bodyBytes(), preConway);
      }
    }
  }

  /**
   * Fold one valid transaction body: its input/output flow into the incremental stake, its fee into
   * the reward pot, and its stake-side certificates into the delegation/registration/pool maps.
   * Body and certificates are decoded before any mutation; a decode failure is caught and skipped
   * (best-effort, like the live tracker) so one surprising transaction never stalls the replay.
   */
  private static void applyTxBody(LedgerState ls, byte[] bodyBytes, boolean preConway) {
    try {
      Transaction tx = ConwayTx.decodeBody(bodyBytes, preConway);
      StakeDelegationCerts.TxStakeCerts certs = StakeDelegationCerts.fromTxBody(bodyBytes);
      ls.applyTransaction(tx);
      ls.accrueFees(tx.fee());
      if (!certs.isEmpty()) {
        ls.applyStakeCerts(certs);
      }
    } catch (RuntimeException e) {
      System.err.println("staking-replay: skipping tx whose body failed to decode: " + e);
    }
  }
}
