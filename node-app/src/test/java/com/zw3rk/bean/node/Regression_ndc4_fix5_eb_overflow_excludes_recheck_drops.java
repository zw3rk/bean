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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * NDC fix5 (L4/R6): the Leios EB overflow excludes what the pre-sign re-check dropped from the
 * body. The EB share is "every snapshot transaction the body did NOT take"; when {@code
 * retainForgeable} took a transaction OUT of the packed body (here: a committee vote under a {@code
 * BOUNDARY_PENDING} view, and the child that spends its output), the repacked body no longer
 * carries it and the share used to pick it up, so bean certified an EB carrying exactly the
 * transaction the re-check had just refused to sign, which stock voters judge against the same
 * post-boundary state and refuse. A transaction the packer merely left out for size stays EB
 * material.
 *
 * <p>Held, in order: {@code V} (a committee vote with two outputs), {@code C} (a payment spending
 * V's first output), {@code P} (a payment), {@code F} (a payment padded so that it does not fit the
 * body limit, which is exactly the size of V, C and P) and {@code G} (a payment spending V's second
 * output, left out of the body for size like F). G is the case the exclusion alone does not cover:
 * it was never in the body, so the re-check did not drop it, yet its parent V is out of the body
 * and so out of the EB.
 */
final class Regression_ndc4_fix5_eb_overflow_excludes_recheck_drops {

  private static final byte[] SECRET = filled(32, 0x07);
  private static final byte[] VKEY = Ed25519.derivePublicKey(SECRET);

  private static final byte[] TABLED_TX = filled(32, 0x70);

  /** A testnet enterprise key address (header 0x60): spendable without a script. */
  private static final byte[] ADDRESS = keyAddress();

  private static final Credential MEMBER = Credential.keyHash(filled(28, 0x01));

  /** RV1: a real hot key, so the vote carries its witness (Conway/UTxO.hs:182-195). */
  private static final byte[] HOT_SECRET = filled(32, 0x11);

  private static final byte[] HOT_VKEY = Ed25519.derivePublicKey(HOT_SECRET);
  private static final byte[] HOT = Blake2b.hash224(HOT_VKEY);

  private static byte[] keyAddress() {
    byte[] address = new byte[29];
    address[0] = 0x60;
    System.arraycopy(Blake2b.hash224(VKEY), 0, address, 1, 28);
    return address;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** One standalone transaction and its id. */
  private record Built(byte[] id, byte[] standalone) {}

  /** {@code input -> output #0 (coin - pad), pad one-lovelace outputs}, fee 0, optional vote. */
  private static Built tx(byte[] inputId, long coin, int pad, boolean committeeVote) {
    return tx(inputId, 0, coin, pad, committeeVote);
  }

  private static Built tx(byte[] inputId, int inputIx, long coin, int pad, boolean committeeVote) {
    CborWriter body = new CborWriter().writeMapHeader(committeeVote ? 4 : 3);
    body.writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputId)
        .writeUInt(inputIx)
        .writeUInt(1)
        .writeArrayHeader(1L + pad);
    body.writeMapHeader(2).writeUInt(0).writeBytes(ADDRESS).writeUInt(1).writeUInt(coin - pad);
    for (int i = 0; i < pad; i++) {
      body.writeMapHeader(2).writeUInt(0).writeBytes(ADDRESS).writeUInt(1).writeUInt(1);
    }
    body.writeUInt(2).writeUInt(0);
    if (committeeVote) {
      // voting_procedures: { [CC_HOT_KEY, hot] : { [tabled tx, 0] : [YES, null] } }
      body.writeUInt(19)
          .writeMapHeader(1)
          .writeArrayHeader(2)
          .writeUInt(0)
          .writeBytes(HOT)
          .writeMapHeader(1)
          .writeArrayHeader(2)
          .writeBytes(TABLED_TX)
          .writeUInt(0)
          .writeArrayHeader(2)
          .writeUInt(1)
          .writeNull();
    }
    byte[] rawBody = body.toByteArray();
    byte[] id = Blake2b.hash256(rawBody);
    CborWriter witnesses =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(committeeVote ? 2 : 1)
            .writeArrayHeader(2)
            .writeBytes(VKEY)
            .writeBytes(Ed25519.sign(SECRET, id));
    if (committeeVote) {
      witnesses.writeArrayHeader(2).writeBytes(HOT_VKEY).writeBytes(Ed25519.sign(HOT_SECRET, id));
    }
    byte[] wits = witnesses.toByteArray();
    byte[] standalone =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(rawBody)
            .writeEncoded(wits)
            .writeBool(true)
            .writeNull()
            .toByteArray();
    return new Built(id, standalone);
  }

  private static GovState tabled() {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    return GovState.EMPTY.applyTx(
        TABLED_TX,
        new Governance.TxGovernance(
            List.of(
                new Governance.ProposalProcedure(
                    0, rewardAccount, new Governance.GovAction.InfoAction())),
            Map.of()));
  }

  /** The mempool with V, C, P, F admitted under {@code view}; returns them in that order. */
  private static List<Built> fixture(
      AtomicReference<ConstitutionalCommitteeState> view, Mempool[] out) {
    // Admitted under `view` as it stands: a pending view judges nothing, so V is admitted under it.
    byte[] inV = filled(32, 0x21);
    byte[] inP = filled(32, 0x23);
    byte[] inF = filled(32, 0x24);
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] in : List.of(inV, inP, inF)) {
      tip.put(
          new Transaction.Input(in, 0),
          new UtxoEntry(1_000, Credential.keyHash(Blake2b.hash224(VKEY)), MultiAsset.EMPTY));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setGovStateSource(Regression_ndc4_fix5_eb_overflow_excludes_recheck_drops::tabled);
    mempool.requireGovState();
    mempool.setCertStateSource((credentials, pools) -> CertState.EMPTY.withCommittee(view.get()));
    mempool.requireCertState();
    mempool.setProtocolMajor(10);
    // V has two outputs: #0 (999) is spent by C, #1 (1) by G.
    Built v = tx(inV, 1_000, 1, true);
    Built c = tx(v.id(), 0, 999, 0, false);
    Built p = tx(inP, 1_000, 0, false);
    Built f = tx(inF, 1_000, 40, false);
    Built g = tx(v.id(), 1, 1, 0, false);
    List<Built> built = List.of(v, c, p, f, g);
    for (Built b : built) {
      Mempool.Result admitted = mempool.admit(b.standalone());
      assertTrue(
          admitted instanceof Mempool.Accepted,
          "fixture: admitted #" + built.indexOf(b) + " " + admitted);
    }
    assertEquals(5, mempool.forgeSnapshot().size());
    out[0] = mempool;
    return built;
  }

  /** A known committee in which the voter's hot key is authorised. */
  private static ConstitutionalCommitteeState known() {
    return ConstitutionalCommitteeState.of(
        Map.of(MEMBER, Optional.of(Credential.keyHash(HOT))), Map.of(MEMBER, 200L));
  }

  private static List<String> ids(List<Mempool.Tx> txs) {
    List<String> ids = new ArrayList<>();
    for (Mempool.Tx tx : txs) {
      ids.add(HexFormat.of().formatHex(tx.transaction().txId()));
    }
    return ids;
  }

  private static String hex(Built b) {
    return HexFormat.of().formatHex(b.id());
  }

  /** The body limit that fits exactly V, C and P. */
  private static long limitFor(Mempool mempool) {
    List<Mempool.Tx> held = mempool.forgeSnapshot();
    return ProducerWiring.packMempoolSnapshotForForge(
            held.subList(0, 3), BlockPacker.Limits.UNBOUNDED)
        .bodySize();
  }

  private static List<RawTx> forge(
      Mempool mempool, AtomicReference<List<Mempool.Tx>> overflow, long limit) {
    return ProducerWiring.productionForgeBodySupplier(
            mempool,
            new AtomicBoolean(),
            () -> new BlockPacker.Limits(limit, 0, 0),
            () -> Era.CONWAY.protocolMajorLow(),
            null,
            null,
            overflow,
            new AtomicReference<>(ForgeTelemetrySink.DIRECT))
        .apply(10);
  }

  /**
   * (-) Under a pending view the re-check takes V out of the body (and C, which spends its output):
   * the overflow holds only F, the transaction left out for size, and not G either, which spends an
   * output of the withheld V.
   */
  @Test
  void theOverflowDoesNotCarryWhatTheRecheckDropped() {
    AtomicReference<ConstitutionalCommitteeState> view =
        new AtomicReference<>(ConstitutionalCommitteeState.BOUNDARY_PENDING);
    Mempool[] box = new Mempool[1];
    List<Built> built = fixture(view, box);
    Mempool mempool = box[0];
    long limit = limitFor(mempool);
    AtomicReference<List<Mempool.Tx>> overflow = new AtomicReference<>(List.of());

    List<RawTx> body = forge(mempool, overflow, limit);

    assertEquals(1, body.size(), "only P is signed");
    assertEquals(List.of(hex(built.get(3))), ids(overflow.get()), "only F rides the EB");
    assertEquals(5, mempool.size(), "withheld at the forge only");
  }

  /** (+) Control: with a known committee V and C ride the body, the overflow is F alone. */
  @Test
  void withAKnownCommitteeTheVoteRidesTheBodyNotTheEb() {
    AtomicReference<ConstitutionalCommitteeState> view = new AtomicReference<>(known());
    Mempool[] box = new Mempool[1];
    List<Built> built = fixture(view, box);
    Mempool mempool = box[0];
    long limit = limitFor(mempool);
    AtomicReference<List<Mempool.Tx>> overflow = new AtomicReference<>(List.of());

    List<RawTx> body = forge(mempool, overflow, limit);

    assertEquals(3, body.size(), "V, C and P are signed");
    assertEquals(
        List.of(hex(built.get(3)), hex(built.get(4))),
        ids(overflow.get()),
        "F and G (left out for size) are EB material; G spends V's second output");
  }

  /**
   * (+) The ordinary EB split is unchanged when the re-check drops nothing: the seams are the same
   * (the 6-argument pack still returns the packed body alone).
   */
  @Test
  void aRecheckThatDropsNothingReportsNothing() {
    AtomicReference<ConstitutionalCommitteeState> view = new AtomicReference<>(known());
    Mempool[] box = new Mempool[1];
    fixture(view, box);
    Mempool mempool = box[0];
    List<Mempool.Tx> held = mempool.forgeSnapshot();

    ProducerWiring.Rechecked rechecked =
        ProducerWiring.packForForgeRecheckedReporting(
            held, held, BlockPacker.Limits.UNBOUNDED, 0, null, mempool.forgeValidationState());

    assertTrue(rechecked.droppedByRecheck().isEmpty());
    assertEquals(5, rechecked.packed().selected().size());
  }
}
