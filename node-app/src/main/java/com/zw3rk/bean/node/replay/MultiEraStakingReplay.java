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
import com.zw3rk.bean.consensus.TPraosHeader;
import com.zw3rk.bean.crypto.Blake2b;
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
 * <p><b>Era scope:</b> <b>Alonzo→Conway</b> — the eras whose four-segment body (with the {@code
 * invalid_transactions} segment Alonzo introduced) {@link ConwayBlockBody} decodes and whose tx
 * value-domain {@link ConwayTx#decodeBody} handles (Conway-compatible; pre-Conway leniency via the
 * {@code preConway} flag). The block producer is dispatched by consensus: the Praos header decode
 * for Babbage/Conway (major ≥ 7), the {@link TPraosHeader} issuer field for Alonzo (major 5–6). The
 * remaining <b>TPraos</b> eras (Shelley/Allegra/Mary, protocol major 2–4) have a three-segment body
 * and are explicitly deferred and rejected loudly here — the next increment's boundary.
 *
 * <p>Operates on the caller's <b>mutable</b> {@link LedgerState} (the documented exception to the
 * immutable default, for replay throughput).
 */
public final class MultiEraStakingReplay {

  private static final HexFormat HEX = HexFormat.of();

  /** Praos was introduced at Babbage (protocol major 7); Shelley→Alonzo (2–6) run TPraos. */
  private static final int FIRST_PRAOS_MAJOR = 7;

  /**
   * Alonzo (protocol major 5) introduced the {@code invalid_transactions} body segment, so Alonzo→
   * Conway share the four-segment body {@link ConwayBlockBody} decodes. Shelley/Allegra/Mary (2–4)
   * have a three-segment body and are deferred until that decode path lands.
   */
  private static final int FIRST_FOUR_SEGMENT_MAJOR = 5;

  private MultiEraStakingReplay() {}

  /**
   * Fold one Alonzo→Conway block into {@code ls}: record its producer, then apply each valid
   * transaction's UTxO/stake flow, fees, and stake-side certificates. A header-only block (no
   * transactions) records only the producer.
   *
   * @throws UnsupportedOperationException for a Shelley/Allegra/Mary or Byron era (deferred — see
   *     class doc), or for an unrecognised block arm.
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
    if (era.protocolMajorLow() < FIRST_FOUR_SEGMENT_MAJOR) {
      throw new UnsupportedOperationException(
          "from-genesis staking replay: Shelley/Allegra/Mary (three-segment body) deferred ("
              + era.displayName()
              + ", protocol major "
              + era.protocolMajorLow()
              + "); Alonzo→Conway (four-segment body) are supported");
    }
    // Pre-Conway value domain (arm < 7: pruned zero assets, deduped set inputs, the dropped `update`
    // field). Alonzo/Babbage are preConway for the tx codec even though Babbage is a Praos era.
    boolean preConway = block.blockArm() < 7;

    // Count this block toward its producer's per-epoch tally (nesBcur): the producer's pool id is
    // Blake2b-224(issuer cold vkey). Praos eras (Babbage/Conway, major ≥ 7) read it via the Praos
    // header decode; the TPraos eras (Alonzo, major 5–6) via the TPraos header's issuer field.
    ls.recordBlock(HEX.formatHex(issuerPoolId(block, era)));

    ConwayBlockBody body = ConwayBlockBody.decode(block.segments());
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      if (bt.valid()) {
        applyTxBody(ls, bt.bodyBytes(), preConway);
      }
    }
  }

  /**
   * The producing pool's id ({@code Blake2b-224(issuer cold vkey)}) for a block, dispatched by era:
   * the Praos header decode for Babbage/Conway (major ≥ 7), the TPraos header's issuer field for
   * Alonzo (major 5–6). Overlay/BFT blocks (pre-decentralisation) carry a genesis-delegate issuer
   * that simply won't match a registered pool — correct, they earn no pool reward.
   */
  private static byte[] issuerPoolId(SegwitBlock block, Era era) {
    if (era.protocolMajorLow() >= FIRST_PRAOS_MAJOR) {
      return BlockHeader.issuerPoolId(block.header());
    }
    return Blake2b.hash224(TPraosHeader.decode(block.header()).issuerVkey());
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
