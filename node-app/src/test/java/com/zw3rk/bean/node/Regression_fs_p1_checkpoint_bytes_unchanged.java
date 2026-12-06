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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * FS-P1: holding the vote-delegation state in persistent maps must not move one byte of a
 * checkpoint. A fixture chain is folded through the composed core sink (UTxO, governance, σ) at
 * protocol major 9, across the major-10 migration, through a rollback and onto another branch; the
 * governance checkpoint and the ledger-state checkpoint are hashed at four points.
 *
 * <p>The expected hashes were taken at {@code d9b141543}, the commit before the change, from this
 * same test. It passes there and must pass on every later commit: the checkpoint bytes are the ones
 * a node that restarts compares its fresh fold against, byte for byte (#157 VERIFY).
 *
 * <p>Batch b003 (2026-10-13) re-took the four governance hashes: the governance checkpoint is
 * format 4 from there on. For this fixture, whose tracker is given no DRep expiry, a format-4 blob
 * is the format-3 blob with the array header 11 to 12, the version 3 to 4 and one trailing CBOR
 * null; nothing else moved, and the four ledger-state hashes are the ones of {@code d9b141543}.
 *
 * <p>Batch b096 (2026-10-13, N4) re-took one ledger-state hash, the one at A. This fixture gives
 * the registered DReps d1 and d2 to the governance tracker only: σ's own record of registrations
 * holds d4 and d5, which it folded. At major 9 σ adds a staker to a DRep's set only when it holds
 * that DRep as registered (cardano-ledger {@code a8202cd7f3} {@code Conway/Rules/Deleg.hs:366-368},
 * {@code Map.adjust} on {@code vsDReps}), so s1 is no longer in a set for d2 at A. The blob at A is
 * the one of {@code d9b141543} with the delegator map's header 2 to 1 and its entry d2 → {s1}
 * removed, 65 bytes; nothing else moved. The major-10 migration rebuilds that set from the account
 * pointer, and the ledger-state hashes at B, C and D are the ones of {@code d9b141543}.
 *
 * <p>Batch w49-red-master (2026-12-06) re-took the four ledger-state hashes (A, B, C, D): audit wave
 * E1 ({@code d3bcf011b}) writes checkpoint format v17 whenever a DRep delegator or account-pointer
 * field is present, so this fixture's ledger-state blob is v17 per d3bcf011b, arity 31→32, with the
 * exact stakeDRep pointer map appended. The governance hashes are untouched.
 */
final class Regression_fs_p1_checkpoint_bytes_unchanged {

  private static final int NET = 0;

  /**
   * The four points, with the hashes of the two checkpoints: the ledger state as written at {@code
   * d9b141543} except at A, the governance state in format 4 (see the class comment).
   */
  private static final String EXPECTED =
      """
      A major 9, four blocks: governance=af32c036b32fa68ec39533c90eb01eccc2b0555094016c4ff283974d100a91b0 ledger=294c1e343b4ce4ddea6551e31a3c84a60ef660d78f7365f52e30d415f9a70421
      B after the major-10 migration: governance=b0a2bd348579f46d120a4d728da826dd1028ba6f93e1e383ccdb2aaff3fdb151 ledger=eec18b7f8fe9455765b8379afa6f3c4d84ad6256dce7a502e8c0dda0a9c44c91
      C three more blocks, then rolled back two: governance=58aa715516974209ab7bbba9104624213f8713c5d1ffa650a47fa4d161fb36f6 ledger=2f5db90b475586a56abdf43309a75fd9de53ff2129932b1dc09f3c757fb3843f
      D another branch from there: governance=8a614a9d5ad5a6e17625ddb1fdef1baf303182e67ae7db65fb9fd758225b3b05 ledger=a81f5a80644b467a6d68651189356f1580b77f45b93dc633bdf0ea2b4ba775ef
      """;

  @Test
  void theCheckpointBytesAfterTheFixtureChainAreTheOnesOfTheCommitBefore(@TempDir Path dir)
      throws Exception {
    Credential d1 = Credential.keyHash(fill(28, 0x61));
    Credential d2 = Credential.keyHash(fill(28, 0x62));
    Credential d3 = Credential.keyHash(fill(28, 0x63));
    Credential d4 = Credential.keyHash(fill(28, 0x64));
    Credential d5 = Credential.scriptHash(fill(28, 0x65));
    Credential[] s = new Credential[9];
    for (int i = 1; i <= 8; i++) {
      s[i] = Credential.keyHash(fill(28, 0x10 + i));
    }

    // The seed a snapshot boot gives the tracker: accounts and registrations made before it.
    Map<Credential, DRep> seeded = new LinkedHashMap<>();
    seeded.put(s[1], new DRep.Credentialed(d1));
    seeded.put(s[2], new DRep.Abstain());
    seeded.put(s[3], new DRep.Credentialed(d3)); // to a DRep that is not registered
    GovernanceTracker governance =
        new GovernanceTracker(GovState.EMPTY, VoteDelegationState.restore(seeded, Set.of(d1, d2)));
    LedgerStateTracker sigma = new LedgerStateTracker();
    GovernanceBoot.followDRepMajor(governance, sigma);

    LedgerPoint snapshot = point(100);
    Transaction.Input funding = new Transaction.Input(fill(32, 0xAA), 0);
    byte[] spendA = txBody(List.of(funding), List.of(txOut(enterpriseAddress(9), 1_000_000)));
    Transaction.Input a0 = new Transaction.Input(ConwayTx.txId(spendA), 0);
    byte[] spendB = txBody(List.of(a0), List.of(txOut(enterpriseAddress(10), 400_000)));
    byte[] poolId = fill(28, 0xA1);

    RawUtxoStore base =
        RawUtxoStore.build(
            dir.resolve("base"),
            List.of(
                    new RawUtxoStore.Entry(
                        fill(32, 0xAA), 0, txOut(enterpriseAddress(1), 9_000_000_000L)))
                .iterator());
    try (base;
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm utxo = new SnapshotUtxoLsm(null, NET, base, overlay, snapshot, 16, 8, null);
      BlockSink sink =
          NodeBootstrap.composeFollowSink(
              utxo, null, governance, null, null, sigma, null, null, null, null, null);
      StringBuilder actual = new StringBuilder();

      sink.applyBlock(
          point(101),
          conwayBlock(
              certificates(registerDRep(d4), registerDRep(d5)),
              certificates(
                  voteDelegation(s[4], drep(d1)),
                  voteDelegation(s[5], drep(d4)),
                  voteDelegation(s[6], pseudoDRep(3)))));
      // Major 9: the re-delegation leaves s1 in d1's set and adds it to d2's.
      sink.applyBlock(
          point(102), conwayBlock(spendA, certificates(voteDelegation(s[1], drep(d2)))));
      // Unregistering d1 clears every account still in its set, s1 included.
      sink.applyBlock(point(103), conwayBlock(certificates(unregisterDRep(d1))));
      sink.applyBlock(
          point(104),
          conwayBlock(
              certificates(deregisterStake(s[5]), voteDelegation(s[7], drep(d5))),
              certificates(poolRegistration(poolId), stakeDelegation(s[8], poolId))));
      record(actual, "A major 9, four blocks", governance, sigma);
      assertTrue(governance.delegationState().delegationOf(s[1]).isEmpty(), "cleared with d1");
      assertTrue(governance.delegationState().delegatorsOf(d5).contains(s[7]));

      governance.setProtocolMajor(10);
      record(actual, "B after the major-10 migration", governance, sigma);
      assertTrue(
          governance.delegationState().delegationOf(s[3]).isEmpty(),
          "the migration drops a delegation to a DRep that is not registered");

      sink.applyBlock(
          point(105),
          conwayBlock(
              certificates(voteDelegation(s[5], drep(d2))),
              certificates(voteDelegation(s[7], drep(d4)), registerDRep(d1))));
      sink.applyBlock(
          point(106), conwayBlock(certificates(voteDelegation(s[2], drep(d1))), spendB));
      sink.applyBlock(point(107), conwayBlock(certificates(unregisterDRep(d4))));
      assertTrue(governance.delegationState().delegationOf(s[7]).isEmpty(), "cleared with d4");
      sink.rollbackTo(point(105));
      record(actual, "C three more blocks, then rolled back two", governance, sigma);
      assertEquals(
          new DRep.Credentialed(d4), governance.delegationState().delegationOf(s[7]).orElseThrow());
      assertFalse(governance.delegationState().delegatorsOf(d5).contains(s[7]), "major 10 moves");

      sink.applyBlock(
          point(108),
          conwayBlock(
              certificates(voteDelegation(s[2], drep(d5))),
              certificates(voteDelegation(s[8], pseudoDRep(2)))));
      record(actual, "D another branch from there", governance, sigma);

      assertEquals(EXPECTED, actual.toString());
    }
  }

  private static void record(
      StringBuilder out, String at, GovernanceTracker governance, LedgerStateTracker sigma)
      throws Exception {
    out.append(at)
        .append(": governance=")
        .append(
            sha256(
                GovStateCheckpointCodec.encode(
                    governance.govState(), governance.delegationState())))
        .append(" ledger=")
        .append(sha256(LedgerStateCheckpointCodec.encode(sigma.ledgerState().snapshot())))
        .append('\n');
  }

  private static String sha256(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  // ── fixtures ────────────────────────────────────────────────────────────────────────────────

  private static LedgerPoint point(long slot) {
    byte[] hash = new byte[32];
    for (int i = 0; i < 8; i++) {
      hash[i] = (byte) (slot >>> (8 * i));
    }
    return new LedgerPoint(slot, hash);
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] enterpriseAddress(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /** transaction_body { 0: inputs, 1: outputs, 2: fee }. */
  private static byte[] txBody(List<Transaction.Input> spends, List<byte[]> outs) {
    CborWriter w = new CborWriter().writeMapHeader(3).writeUInt(0).writeArrayHeader(spends.size());
    for (Transaction.Input in : spends) {
      w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }
    w.writeUInt(1).writeArrayHeader(outs.size());
    for (byte[] o : outs) {
      w.writeEncoded(o);
    }
    return w.writeUInt(2).writeUInt(0).toByteArray();
  }

  /** transaction_body { 0: [], 1: [], 2: 0, 4: certificates }. */
  private static byte[] certificates(byte[]... certificates) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(4)
            .writeArrayHeader(certificates.length);
    for (byte[] certificate : certificates) {
      w.writeEncoded(certificate);
    }
    return w.toByteArray();
  }

  private static CborWriter credential(CborWriter w, Credential credential) {
    return w.writeArrayHeader(2)
        .writeUInt(credential.isScript() ? 1 : 0)
        .writeBytes(credential.hash());
  }

  /** drep = [0, key hash] / [1, script hash]. */
  private static byte[] drep(Credential credential) {
    return credential(new CborWriter(), credential).toByteArray();
  }

  /** drep = [2] (always abstain) / [3] (always no confidence). */
  private static byte[] pseudoDRep(int tag) {
    return new CborWriter().writeArrayHeader(1).writeUInt(tag).toByteArray();
  }

  /** reg_drep_cert = (16, drep_credential, coin, anchor / nil). */
  private static byte[] registerDRep(Credential drep) {
    return credential(new CborWriter().writeArrayHeader(4).writeUInt(16), drep)
        .writeUInt(1)
        .writeNull()
        .toByteArray();
  }

  /** unreg_drep_cert = (17, drep_credential, coin). */
  private static byte[] unregisterDRep(Credential drep) {
    return credential(new CborWriter().writeArrayHeader(3).writeUInt(17), drep)
        .writeUInt(1)
        .toByteArray();
  }

  /** unreg_cert = (8, stake_credential, coin). */
  private static byte[] deregisterStake(Credential staker) {
    return credential(new CborWriter().writeArrayHeader(3).writeUInt(8), staker)
        .writeUInt(1)
        .toByteArray();
  }

  /** vote_deleg_cert = (9, stake_credential, drep). */
  private static byte[] voteDelegation(Credential staker, byte[] drep) {
    return credential(new CborWriter().writeArrayHeader(3).writeUInt(9), staker)
        .writeEncoded(drep)
        .toByteArray();
  }

  /** stake_delegation = (2, stake_credential, pool_keyhash). */
  private static byte[] stakeDelegation(Credential staker, byte[] poolId) {
    return credential(new CborWriter().writeArrayHeader(3).writeUInt(2), staker)
        .writeBytes(poolId)
        .toByteArray();
  }

  /** pool_registration = (3, operator, vrf, pledge, cost, margin, reward_account, owners, …). */
  private static byte[] poolRegistration(byte[] poolId) {
    return new CborWriter()
        .writeArrayHeader(10)
        .writeUInt(3)
        .writeBytes(poolId)
        .writeBytes(fill(32, 0x01))
        .writeUInt(0)
        .writeUInt(170_000_000L)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1)
        .writeBytes(fill(29, 0xE0))
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeNull()
        .toByteArray();
  }

  /** A Conway block: [7, [header, bodies, witness sets, auxiliary data, invalid]]. */
  private static byte[] conwayBlock(byte[]... txBodies) {
    CborWriter b =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header())
            .writeArrayHeader(txBodies.length);
    for (byte[] body : txBodies) {
      b.writeEncoded(body);
    }
    b.writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      b.writeMapHeader(0);
    }
    return b.writeMapHeader(0).writeArrayHeader(0).toByteArray();
  }

  private static byte[] header() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }
}
