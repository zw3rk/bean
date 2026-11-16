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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.leios.LeiosEbApplicator;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosSeenTxSet;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The Linear Leios D1 binding ({@code lode/plan/multi-fork-leios-handoff.md}): a {@link
 * LeiosEbApplicator.TxApplier TxApplier&lt;LedgerHandle&gt;} ({@link LedgerHandleTxApplier}) that
 * decodes a standalone Dijkstra transaction, validates it phase-1 against a {@link LedgerHandle}'s
 * UTxO view, and (only on success) returns the handle extended with the tx's forward diff. These
 * tests pin three outcomes:
 *
 * <ul>
 *   <li>(+) a valid Conway-shaped Dijkstra tx applied to a handle yields a successor whose view
 *       shows the spent input gone (tombstoned) and the created output present (byte-identical raw
 *       TxOut);
 *   <li>(-) an invalid tx (missing input / bad witness) is REJECTED — the applier throws and the
 *       caller's handle reference is unchanged (no partial apply);
 *   <li>(+) a {@link LeiosEbApplicator#applyEb} smoke over real handles: an EB referencing ≥1 tx
 *       applies over a forked handle and the resulting view is correct (CIP-0164 §9 semantics —
 *       in-order, work-reuse — unchanged from the abstract-{@code S} model).
 * </ul>
 *
 * <p>The wire builders mirror {@code DijkstraLedgerValidatorTest} (the Increment-1b vectors) so the
 * validation semantics this binding drives are exactly those already pinned at the ledger layer.
 */
final class LedgerHandleTxApplierTest {

  private static final byte[] SEED = filled(32, 0x42);
  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final long SLOT = 100;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  // ---- wire builders (mirrored from DijkstraLedgerValidatorTest) -------------

  /** A Conway-shaped tx_body {0: set[input], 1: [output], 2: fee} (keys 0-22 are unchanged). */
  private static byte[] conwayShapedBody(
      byte[] inputTxId, long index, byte[] address, long coin, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0) // inputs
        .writeTag(258) // set
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(index)
        .writeUInt(1) // outputs
        .writeArrayHeader(1)
        .writeMapHeader(2) // post-alonzo output {0: addr, 1: value}
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2) // fee
        .writeUInt(fee)
        .toByteArray();
  }

  /**
   * The raw CBOR of one post-alonzo output {0: addr, 1: coin} — what a settled UTxO entry holds.
   */
  private static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /** Wrap a body + raw witness set + nil aux into the 3-element Dijkstra transaction. */
  private static byte[] standaloneTx(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  /** A witness set carrying one vkey witness {0: [[vkey, signature]]} that signs {@code bodyId}. */
  private static byte[] vkeyWitnessSet(byte[] vkey, byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  /**
   * A settled store seeded with one key-locked UTxO at {@code (inputTxId, 0)} holding {@code coin}
   * lovelace, locked by {@code payCred} — the input a valid tx will spend.
   */
  private static LsmUtxoStore settledWith(Path dir, byte[] inputTxId, byte[] address, long coin)
      throws IOException {
    LsmUtxoStore s = LsmUtxoStore.create(dir, BPK);
    s.put(inputTxId, 0, txOut(address, coin), 5);
    s.flush(5);
    return s;
  }

  // ---- (+) a valid tx advances the handle: input spent, output created -------

  @Test
  void validTxAdvancesHandleSpendingInputAndCreatingOutput(@TempDir Path dir) throws Exception {
    // The witness key hash is the spent input's payment credential; value conserves (1_170_000 in =
    // 1_000_000 out + 170_000 fee). The input address must hash to the witness key (so the seeded
    // entry is key-locked by the witness), so use the witness key's own enterprise address.
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] keyHash = Blake2b.hash224(vkey);
    byte[] inAddr = enterprise(keyHash); // enterprise: header 0x60 ‖ payment key hash
    byte[] outAddr = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11);
    byte[] inputTxId = filled(32, 0xAB);

    byte[] rawBody = conwayShapedBody(inputTxId, 0, outAddr, 1_000_000, 170_000);
    byte[] bodyId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, bodyId));

    try (LsmUtxoStore s = settledWith(dir, inputTxId, inAddr, 1_170_000)) {
      LedgerHandle base = LedgerHandle.base(s);
      // Sanity: the input is live and the (yet-uncreated) output is absent in the base view.
      assertTrue(base.get(inputTxId, 0).isPresent(), "input live in the base handle");

      LedgerHandle next = new LedgerHandleTxApplier(SLOT).apply(base, tx);

      // The spent input is gone (tombstoned) in the successor's view ...
      assertTrue(next.get(inputTxId, 0).isEmpty(), "spent input no longer in the view");
      // ... and the created output is present, byte-identical to the tx's raw TxOut bytes.
      byte[] txId = Blake2b.hash256(rawBody);
      byte[] expectedOut = ConwayTx.rawOutputs(rawBody).get(0);
      assertArrayEquals(
          expectedOut, next.get(txId, 0).orElseThrow(), "created output present, verbatim");
      assertEquals(1, next.depth(), "one new layer at the applier slot");
      // The parent (base) is immutable — the input is still live there.
      assertTrue(base.get(inputTxId, 0).isPresent(), "parent handle unchanged (immutable fork)");
    }
  }

  // ---- (-) a missing-input tx is rejected; the handle is NOT advanced --------

  @Test
  void rejectsMissingInputLeavingHandleUnchanged(@TempDir Path dir) throws Exception {
    // The spent input is NOT in the settled view -> BadInputsUTxO (UTXO rule). The applier must
    // throw and leave the caller's handle reference untouched (no partial apply).
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] inputTxId = filled(32, 0x09);
    byte[] outAddr = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11);
    byte[] rawBody = conwayShapedBody(inputTxId, 0, outAddr, 1_000_000, 170_000);
    byte[] bodyId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, bodyId));

    // A settled store holding an unrelated UTxO (so the handle is non-trivial but lacks the input).
    try (LsmUtxoStore s = settledWith(dir, filled(32, 0xCC), com.zw3rk.bean.testkit.TestAddresses.enterprise(0x20), 9)) {
      LedgerHandle base = LedgerHandle.base(s);
      LedgerHandleTxApplier applier = new LedgerHandleTxApplier(SLOT);

      assertThrows(ValidationException.class, () -> applier.apply(base, tx));
      // No partial apply: depth unchanged, the unrelated UTxO still the only thing in view.
      assertEquals(0, base.depth(), "rejected tx adds no layer");
      assertTrue(base.get(inputTxId, 0).isEmpty(), "rejected tx created no output in the view");
    }
  }

  @Test
  void rejectsBadWitnessLeavingHandleUnchanged(@TempDir Path dir) throws Exception {
    // The input is key-locked by a DIFFERENT key hash than the present witness -> UTXOW failure.
    // The applier must throw and not advance the handle.
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] otherHash = filled(28, 0x55); // not the witness key's hash
    byte[] inAddr = enterprise(otherHash);
    byte[] outAddr = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11);
    byte[] inputTxId = filled(32, 0xAB);
    byte[] rawBody = conwayShapedBody(inputTxId, 0, outAddr, 1_000_000, 170_000);
    byte[] bodyId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, bodyId)); // valid sig, wrong key

    try (LsmUtxoStore s = settledWith(dir, inputTxId, inAddr, 1_170_000)) {
      LedgerHandle base = LedgerHandle.base(s);
      LedgerHandleTxApplier applier = new LedgerHandleTxApplier(SLOT);

      assertThrows(ValidationException.class, () -> applier.apply(base, tx));
      assertEquals(0, base.depth(), "rejected tx adds no layer");
      // The input the tx tried to spend is STILL live in the handle (not tombstoned).
      assertTrue(base.get(inputTxId, 0).isPresent(), "input still live after a rejected spend");
    }
  }

  // ---- (+) LeiosEbApplicator<LedgerHandle> smoke over a forked handle ---------

  @Test
  void appliesEbOverForkedHandle(@TempDir Path dir) throws Exception {
    // A two-tx chain through one EB: tx1 spends the seeded input and creates a new output; tx2
    // spends tx1's output and creates its own. Applied in EB order over a FORKED handle, the final
    // view must show only tx2's output live, with tx1's intermediate output already consumed.
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] keyHash = Blake2b.hash224(vkey);
    byte[] addr =
        enterprise(keyHash); // the witness key's own address, so each output is re-spendable
    byte[] seedInput = filled(32, 0xAB);

    // tx1: seedInput(1_170_000) -> out0(1_000_000) + fee 170_000
    byte[] body1 = conwayShapedBody(seedInput, 0, addr, 1_000_000, 170_000);
    byte[] body1Id = Blake2b.hash256(body1);
    byte[] tx1 = standaloneTx(body1, vkeyWitnessSet(vkey, body1Id));
    byte[] tx1Hash = Blake2b.hash256(tx1);

    // tx2: tx1#0(1_000_000) -> out0(900_000) + fee 100_000
    byte[] body2 = conwayShapedBody(body1Id, 0, addr, 900_000, 100_000);
    byte[] body2Id = Blake2b.hash256(body2);
    byte[] tx2 = standaloneTx(body2, vkeyWitnessSet(vkey, body2Id));
    byte[] tx2Hash = Blake2b.hash256(tx2);

    try (LsmUtxoStore s = settledWith(dir, seedInput, addr, 1_170_000)) {
      LedgerHandle base = LedgerHandle.base(s);
      // O(1) fork: a speculative handle is just the retained base reference.
      LedgerHandle fork = base;

      EndorserBlock eb =
          new EndorserBlock(
              java.util.List.of(
                  new EndorserBlock.TxRef(tx1Hash, tx1.length),
                  new EndorserBlock.TxRef(tx2Hash, tx2.length)));
      Map<String, byte[]> bytesByHash =
          Map.of(
              java.util.HexFormat.of().formatHex(tx1Hash), tx1,
              java.util.HexFormat.of().formatHex(tx2Hash), tx2);

      LeiosSeenTxSet reuse = new LeiosSeenTxSet();
      LedgerHandle after =
          LeiosEbApplicator.applyEb(fork, eb, bytesByHash, reuse, new LedgerHandleTxApplier(SLOT));

      // tx2's output is live; tx1's intermediate output and the seed input are both consumed.
      assertArrayEquals(
          ConwayTx.rawOutputs(body2).get(0),
          after.get(body2Id, 0).orElseThrow(),
          "tx2 output live");
      assertTrue(after.get(body1Id, 0).isEmpty(), "tx1's output spent by tx2");
      assertTrue(after.get(seedInput, 0).isEmpty(), "seed input spent by tx1");
      // DC27: applyEb only reads the reuse set; the caller marks it once the fork is committed.
      assertEquals(0, reuse.size(), "the apply itself marks nothing");
      reuse.markAllSeen(SLOT, eb);
      assertEquals(2, reuse.size(), "both txs recorded as seen (§9 work-reuse set)");
      assertEquals(2, after.depth(), "one layer per applied tx");
      // The fork point (base) is untouched — the seed input is still live there.
      assertTrue(base.get(seedInput, 0).isPresent(), "fork point unchanged");
    }
  }

  @Test
  void ebReuseSetSkipsAlreadySeenTx(@TempDir Path dir) throws Exception {
    // CIP-0164 §9 work-reuse: a tx already in the reuse set is NOT re-applied — over real handles
    // that means its layer is not produced (so a self-double-spend is not even attempted). Mark tx1
    // seen; applying an EB of [tx1, tx2] then only applies tx2 (which would FAIL if tx1 had run and
    // produced tx1#0, but tx2 here spends the SEED input, so it stands alone and succeeds).
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] keyHash = Blake2b.hash224(vkey);
    byte[] addr = enterprise(keyHash);
    byte[] seedInput = filled(32, 0xAB);

    byte[] body1 = conwayShapedBody(seedInput, 0, addr, 500_000, 100_000);
    byte[] tx1 = standaloneTx(body1, vkeyWitnessSet(vkey, Blake2b.hash256(body1)));
    byte[] tx1Hash = Blake2b.hash256(tx1);

    // tx2 also spends the SEED input (so applying BOTH would double-spend); with tx1 in the reuse
    // set only tx2 runs and succeeds.
    byte[] body2 = conwayShapedBody(seedInput, 0, addr, 1_000_000, 170_000);
    byte[] body2Id = Blake2b.hash256(body2);
    byte[] tx2 = standaloneTx(body2, vkeyWitnessSet(vkey, body2Id));
    byte[] tx2Hash = Blake2b.hash256(tx2);

    try (LsmUtxoStore s = settledWith(dir, seedInput, addr, 1_170_000)) {
      LedgerHandle base = LedgerHandle.base(s);
      EndorserBlock eb =
          new EndorserBlock(
              java.util.List.of(
                  new EndorserBlock.TxRef(tx1Hash, tx1.length),
                  new EndorserBlock.TxRef(tx2Hash, tx2.length)));
      // Only tx2's bytes are supplied — tx1 is reused (skipped), so its bytes are never fetched.
      Map<String, byte[]> bytesByHash = Map.of(java.util.HexFormat.of().formatHex(tx2Hash), tx2);
      LeiosSeenTxSet reuse = new LeiosSeenTxSet();
      reuse.markSeen(SLOT - 1, tx1Hash); // applied by an earlier committed EB

      LedgerHandle after =
          LeiosEbApplicator.applyEb(base, eb, bytesByHash, reuse, new LedgerHandleTxApplier(SLOT));

      assertEquals(1, after.depth(), "only tx2 applied (tx1 reused, not re-applied)");
      assertArrayEquals(
          ConwayTx.rawOutputs(body2).get(0),
          after.get(body2Id, 0).orElseThrow(),
          "tx2 output live");
    }
  }

  @Test
  void applyReturnsTheSameHandleOnReuseOnlyEb(@TempDir Path dir) throws Exception {
    // An EB whose only reference is already in the reuse set applies nothing: applyEb returns the
    // base handle unchanged (assertSame — no new layer, no copy).
    byte[] txHash = filled(32, 0x07);
    try (LsmUtxoStore s = settledWith(dir, filled(32, 0xAB), com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), 1)) {
      LedgerHandle base = LedgerHandle.base(s);
      EndorserBlock eb = new EndorserBlock(java.util.List.of(new EndorserBlock.TxRef(txHash, 1)));
      LeiosSeenTxSet reuse = new LeiosSeenTxSet();
      reuse.markSeen(SLOT - 1, txHash);
      LedgerHandle after =
          LeiosEbApplicator.applyEb(base, eb, Map.of(), reuse, new LedgerHandleTxApplier(SLOT));
      assertSame(base, after, "reuse-only EB leaves the handle unchanged");
    }
  }

  @Test
  void ledgerBearingProfileKeepsPoolRegistrationAndVotingLive(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] keyHash = Blake2b.hash224(vkey);
    byte[] address = enterprise(keyHash);
    ProtocolParams pparams = new ProtocolParams(0, 0, 0, 500_000_000L);

    byte[] poolInput = filled(32, 0xD1);
    byte[] poolBody = poolRegistrationBody(poolInput, address, keyHash);
    byte[] poolTx = standaloneTx(poolBody, vkeyWitnessSet(vkey, Blake2b.hash256(poolBody)));
    try (LsmUtxoStore store =
        settledWith(dir.resolve("pool"), poolInput, address, 1_000_170_000L)) {
      LedgerHandleTxApplier applier = liveApplier(pparams, CertState.EMPTY, GovState.EMPTY);
      assertEquals(
          1,
          applier.apply(LedgerHandle.base(store), poolTx).depth(),
          "a valid first pool registration remains live with certificate state wired");
    }

    byte[] parentTxId = filled(32, 0xD2);
    Governance.ProposalProcedure info =
        new Governance.ProposalProcedure(
            0, rewardAddress(keyHash), new Governance.GovAction.InfoAction());
    GovState governance =
        GovState.EMPTY.applyTx(parentTxId, new Governance.TxGovernance(List.of(info), Map.of()));
    byte[] voteInput = filled(32, 0xD3);
    byte[] voteBody = voteBody(voteInput, address, keyHash, parentTxId);
    byte[] voteTx = standaloneTx(voteBody, vkeyWitnessSet(vkey, Blake2b.hash256(voteBody)));
    try (LsmUtxoStore store = settledWith(dir.resolve("vote"), voteInput, address, 1_170_000L)) {
      LedgerHandleTxApplier applier = liveApplier(pparams, CertState.EMPTY, governance);
      assertEquals(
          1,
          applier.apply(LedgerHandle.base(store), voteTx).depth(),
          "a valid vote on a live parent action remains live with governance state wired");
    }
  }

  private static LedgerHandleTxApplier liveApplier(
      ProtocolParams pparams, CertState certState, GovState govState) {
    LedgerHandleTxApplier applier =
        new LedgerHandleTxApplier(SLOT, pparams, 0, certState, govState, true);
    applier.setRewardAccounts(
        new RewardAccountView() {
          @Override
          public Accounts lookup(
              java.util.Collection<com.zw3rk.bean.ledger.conway.Credential> credentials) {
            return new Accounts(new java.util.LinkedHashSet<>(credentials), Map.of(), 1);
          }

          @Override
          public long accountsVersion() {
            return 1;
          }
        });
    return applier;
  }

  private static byte[] poolRegistrationBody(byte[] input, byte[] address, byte[] poolId) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(input)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(txOut(address, 500_000_000L))
        .writeUInt(2)
        .writeUInt(170_000)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(10)
        .writeUInt(3)
        .writeBytes(poolId)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(170_000_000L)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1)
        .writeBytes(rewardAddress(poolId))
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeNull()
        .toByteArray();
  }

  private static byte[] voteBody(byte[] input, byte[] address, byte[] voter, byte[] actionTxId) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(input)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(txOut(address, 1_000_000L))
        .writeUInt(2)
        .writeUInt(170_000)
        .writeUInt(19)
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(2)
        .writeBytes(voter)
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeBytes(actionTxId)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeNull()
        .toByteArray();
  }

  private static byte[] rewardAddress(byte[] credential) {
    byte[] address = new byte[29];
    address[0] = (byte) 0xE0;
    System.arraycopy(credential, 0, address, 1, 28);
    return address;
  }

  /**
   * A 29-byte enterprise testnet address: header 0x60 (type 6 — key-hash payment, no stake) ‖ hash.
   */
  private static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60; // enterprise (NOT_BASE bit set), key-hash payment, testnet network id 0
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }
}
