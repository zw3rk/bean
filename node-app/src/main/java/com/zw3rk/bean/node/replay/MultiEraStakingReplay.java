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
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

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
 * <p><b>Era scope:</b> <b>Shelley→Conway</b> (every staking era). Transactions are folded straight
 * from the raw tx-bodies segment via {@link ConwayTx#decodeBody} with the era's value domain
 * (pre-Conway leniency via the {@code preConway} flag — verified to decode all Shelley→Babbage
 * shapes), skipping the {@code invalid_transactions} segment when present (Alonzo+). The block
 * producer is dispatched by consensus: the Praos header decode for Babbage/Conway (major ≥ 7), the
 * {@link TPraosHeader} issuer field for Shelley→Alonzo (major 2–6). <b>Byron</b> (major 0–1) carries
 * no stake (bootstrap-address outputs have no staking credential) and is deferred — rejected loudly.
 *
 * <p>Operates on the caller's <b>mutable</b> {@link LedgerState} (the documented exception to the
 * immutable default, for replay throughput).
 */
public final class MultiEraStakingReplay {

  private static final HexFormat HEX = HexFormat.of();

  /** Praos was introduced at Babbage (protocol major 7); Shelley→Alonzo (2–6) run TPraos. */
  private static final int FIRST_PRAOS_MAJOR = 7;

  /**
   * Shelley (protocol major 2) is the first staking era. Byron (0–1) carries no stake/delegation —
   * its bootstrap-address outputs have no staking credential — so it is deferred (the UTxO it
   * contributes adds no stake). The {@code invalid_transactions} body segment exists only from
   * Alonzo (major 5); we read it when present and treat all transactions as valid otherwise.
   */
  private static final int FIRST_STAKING_MAJOR = 2;
  private static final int INVALID_TX_SEGMENT = 3; // segment index of invalid_transactions (Alonzo+)

  private MultiEraStakingReplay() {}

  /**
   * A sink for the constitutional-committee hot-key authorizations a block carries (cert tags 14
   * {@code auth_committee_hot} / 15 {@code resign_committee_cold}). The live snapshot path reads
   * these from the bootstrap snapshot's {@code CertState} {@code VState}; a from-genesis replay must
   * fold them itself so the committee that feeds RATIFY can actually vote (votes are keyed by hot
   * credential). {@link #IGNORE} discards them (the stake-only callers).
   */
  public interface CommitteeAuthSink {
    /** Member {@code cold} authorizes voting hot credential {@code hot} (replaces any prior). */
    void authorize(Credential cold, Credential hot);

    /** Member {@code cold} resigns — its hot authorization is dropped. */
    void resign(Credential cold);

    /** A sink that discards committee authorizations (for the stake-only replay callers). */
    CommitteeAuthSink IGNORE =
        new CommitteeAuthSink() {
          @Override
          public void authorize(Credential cold, Credential hot) {}

          @Override
          public void resign(Credential cold) {}
        };
  }

  /**
   * Fold one Shelley→Conway block into {@code ls}: record its producer, then apply each valid
   * transaction's UTxO/stake flow, fees, and stake-side certificates. A header-only block (no
   * transactions) records only the producer. Committee hot-key authorizations are discarded (see
   * {@link #applyBlock(LedgerState, byte[], CommitteeAuthSink)}).
   *
   * @throws UnsupportedOperationException for a Byron era (deferred — no stake; see class doc), or
   *     for an unrecognised block arm.
   */
  public static void applyBlock(LedgerState ls, byte[] rawBlock) {
    applyBlock(ls, rawBlock, CommitteeAuthSink.IGNORE);
  }

  /**
   * As {@link #applyBlock(LedgerState, byte[])}, additionally routing the block's committee hot-key
   * authorizations (cert tags 14/15) to {@code committeeSink} — folded in the same single decode
   * pass (committee certs are rare, so a separate decode would needlessly double the replay cost).
   *
   * @throws UnsupportedOperationException for a Byron era (deferred — no stake; see class doc), or
   *     for an unrecognised block arm.
   */
  public static void applyBlock(
      LedgerState ls, byte[] rawBlock, CommitteeAuthSink committeeSink) {
    SegwitBlock block = SegwitBlock.decode(rawBlock);
    Era era =
        block
            .era()
            .orElseThrow(
                () ->
                    new UnsupportedOperationException(
                        "unrecognised block arm " + block.blockArm()));
    if (era.protocolMajorLow() < FIRST_STAKING_MAJOR) {
      throw new UnsupportedOperationException(
          "from-genesis staking replay: Byron carries no stake, deferred ("
              + era.displayName()
              + ", protocol major "
              + era.protocolMajorLow()
              + "); Shelley→Conway are supported");
    }
    // Pre-Conway value domain (arm < 7: pruned zero assets, deduped set inputs, the dropped `update`
    // field — handles every Shelley→Babbage tx shape). Conway (arm 7) stays strict.
    boolean preConway = block.blockArm() < 7;

    // Count this block toward its producer's per-epoch tally (nesBcur): the producer's pool id is
    // Blake2b-224(issuer cold vkey). Praos eras (Babbage/Conway, major ≥ 7) read it via the Praos
    // header decode; the TPraos eras (Shelley→Alonzo, major 2–6) via the TPraos header's issuer.
    ls.recordBlock(HEX.formatHex(issuerPoolId(block, era)));

    // Fold the transactions from the raw tx-bodies segment (segment 0). A phase-2-INVALID one (named
    // by the invalid_transactions segment, present only Alonzo+) folds its COLLATERAL instead of its
    // regular flow — not nothing (A-HIGH/A-MED-08 below). One decode per body, via the era's value
    // domain — no era-specific body decoder needed.
    List<byte[]> segments = block.segments();
    List<byte[]> bodies = ConwayTx.rawItems(segments.get(0));
    Set<Integer> invalid =
        segments.size() > INVALID_TX_SEGMENT
            ? ConwayTx.decodeInvalidTransactions(segments.get(INVALID_TX_SEGMENT))
            : Set.of();
    for (int i = 0; i < bodies.size(); i++) {
      if (invalid.contains(i)) {
        applyInvalidTxCollateral(ls, bodies.get(i), preConway);
      } else {
        applyTxBody(ls, bodies.get(i), preConway, committeeSink);
      }
    }
  }

  /**
   * A-MED-08: fold a phase-2-<b>invalid</b> transaction's collateral — the half the boot replay used
   * to skip entirely, which is the #159 class the live {@code LedgerState}/accounting path already
   * fixed.
   *
   * <p>A failed-script transaction still mutates the UTxO: its collateral inputs are consumed and
   * (Babbage rule) a collateral-return output is produced at index = the number of regular outputs.
   * Dropping that from the incremental stake <em>under</em>-counts σ (collateral inputs are usually
   * enterprise — a no-op consume — while the return lands at a stake-bearing base address), so the
   * boot-replayed mark/set/go snapshots diverge from live-follow on any chain containing a
   * phase-2-failed transaction and marginal leadership blocks false-reject (#158/#159).
   *
   * <p>The forfeited collateral also accrues to the fees pot (cardano-ledger's UTXOS {@code IsValid
   * False} arm adds {@code collAdaBalance} to {@code utxosFees}); with no UTxO view here the declared
   * {@code total_collateral} (body key 17) is the designed substitute — see {@link
   * LedgerState#accrueCollateralFees}, which under-accrues rather than guessing when the field is
   * absent. Its regular inputs/outputs, certificates, withdrawals and stated fee are NOT applied —
   * a phase-2-invalid transaction contributes none of them.
   *
   * <p>Errors are handled exactly as {@link #applyTxBody} does: recorded into the σ-fold census
   * (clean drop vs PARTIAL) so a boot-time σ hole stays visible, never swallowed.
   */
  private static void applyInvalidTxCollateral(
      LedgerState ls, byte[] bodyBytes, boolean preConway) {
    final int mark = ls.undoMark();
    boolean mutated = false;
    try {
      Transaction tx = ConwayTx.decodeBody(bodyBytes, preConway);
      mutated = true; // everything below mutates; a throw past here cannot be treated as a no-op
      ls.applyInvalidTransactionCollateral(tx);
      ls.accrueCollateralFees(tx);
    } catch (RuntimeException e) {
      boolean clean = !mutated || ls.undoToMark(mark);
      long total =
          clean
              ? ls.sigmaFoldCensus().recordDropped("staking-replay invalid-tx collateral: " + e)
              : ls.sigmaFoldCensus().recordPartial("staking-replay invalid-tx collateral: " + e);
      System.err.printf(
          "⚠️ σ DIVERGENCE: staking-replay dropped a phase-2-invalid transaction's collateral%s."
              + " Its collateral consumption / return is missing from σ and is never retried."
              + " σ-fold drops so far: %d. Cause: %s%n",
          clean ? "" : " AFTER PARTIALLY APPLYING IT (σ is now internally inconsistent)", total, e);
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
   * Body and certificates are decoded before any mutation; a failure is caught and skipped
   * (best-effort, like the live tracker) so one surprising transaction never stalls the replay.
   *
   * <p><b>Counted, not swallowed</b> — the boot-replay twin of {@code
   * LedgerStateTracker.applyTxBody}. A skipped body's delegations / registrations / pool params /
   * withdrawals never reach σ and the replay never revisits it, so the drop is recorded into the
   * {@link LedgerState}'s {@link com.zw3rk.bean.ledger.conway.SigmaFoldCensus} — the same
   * counter the live fold feeds and the node's periodic status lines report, so a σ hole created
   * during boot is still visible hours later. The replay runs <b>unjournalled</b> (no {@code
   * beginBlock} frame), so a mutation-phase failure cannot be unwound and is honestly recorded as
   * {@code PARTIAL} rather than as a clean skip.
   */
  private static void applyTxBody(
      LedgerState ls, byte[] bodyBytes, boolean preConway, CommitteeAuthSink committeeSink) {
    final int mark = ls.undoMark();
    boolean mutated = false;
    try {
      Transaction tx = ConwayTx.decodeBody(bodyBytes, preConway);
      StakeDelegationCerts.TxStakeCerts certs = StakeDelegationCerts.fromTxBody(bodyBytes);
      mutated = true; // everything below mutates; a throw past here cannot be treated as a no-op
      ls.applyTransaction(tx);
      ls.accrueFees(tx.fee());
      if (!certs.isEmpty()) {
        ls.applyStakeCerts(certs);
      }
      // Fold the committee hot-key authorizations from the already-decoded certs (no extra decode).
      foldCommitteeCerts(tx.certificates().certs(), committeeSink);
    } catch (RuntimeException e) {
      boolean clean = !mutated || ls.undoToMark(mark);
      long total =
          clean
              ? ls.sigmaFoldCensus().recordDropped("staking-replay tx: " + e)
              : ls.sigmaFoldCensus().recordPartial("staking-replay tx: " + e);
      System.err.printf(
          "⚠️ σ DIVERGENCE: staking-replay dropped a transaction it could not fold%s."
              + " Its stake certificates and UTxO flow are missing from σ and are never retried."
              + " σ-fold drops so far: %d. Cause: %s%n",
          clean ? "" : " AFTER PARTIALLY APPLYING IT (σ is now internally inconsistent)", total, e);
    }
  }

  /**
   * Route a transaction's constitutional-committee certificates to {@code sink}: tag 14 {@code
   * auth_committee_hot} → {@link CommitteeAuthSink#authorize}, tag 15 {@code resign_committee_cold}
   * → {@link CommitteeAuthSink#resign}. All other certificate kinds are inert here (folded into the
   * stake ledger elsewhere). Package-visible for unit testing without a full block.
   */
  static void foldCommitteeCerts(List<Cert> certs, CommitteeAuthSink sink) {
    for (Cert cert : certs) {
      switch (cert) {
        case Cert.AuthHotCommittee a -> sink.authorize(a.cold(), a.hot());
        case Cert.ResignColdCommittee r -> sink.resign(r.cold());
        default -> {
          /* not a committee cert */
        }
      }
    }
  }
}
