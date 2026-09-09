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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.leios.LeiosEbValidatingGate;
import com.zw3rk.bean.node.localclient.LedgerHandleTxApplier;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>Vote-time BadInputsUTxO forensics — SPENT vs NEVER_SEEN</b>.
 *
 * <p>The live producer reports {@code vote-validate: mode=MONITOR checked=220 invalid=27}, and
 * 27/27 of those invalids are {@code input not found in UTxO: <txid>#0}. That message is ambiguous
 * about the only thing that matters: bean's UTxO backing is <b>three</b>-state ({@link
 * UtxoLookup.Present} / {@link UtxoLookup.Tombstone} / {@link UtxoLookup.Absent}), and phase-1
 * collapses the last two into one boolean.
 *
 * <ul>
 *   <li>a <b>Tombstone</b> means bean already applied the spending transaction — the closure entry
 *       is a legitimate re-reference (CIP-0164 §9 reuse; the fold path's twin defect is pinned by
 *       {@code Regression_gateb_reref_across_ebs}) and the refusal is <b>ours</b>;
 *   <li>an <b>Absent</b> means the output was never on bean's chain — the EB is genuinely invalid,
 *       or bean's ledger view has a real hole;
 *   <li>a <b>Present</b> would mean the handle HAS the output while phase-1 said it did not — an
 *       input-resolution defect in bean itself. It must always read zero.
 * </ul>
 *
 * <p>This pins the measurement seam that tells them apart: {@link
 * EbFoldingBlockSink.Verdict#detail} is populated by {@code LeiosEbValidatingGate} from the 3-state
 * lookup on the very handle the failing transaction was validated against. Measurement only — no
 * verdict changes, nothing is classified on the success path, and the number of extra lookups is
 * capped.
 *
 * <p>Synthetic ground truth, no oracle: a settled {@code G#0} and spends whose expected state is
 * known by construction, driven through the production {@link LeiosEbValidatingGate} over a real
 * {@link LedgerHandle}.
 */
final class Regression_gateb_missing_input_states {

  private static final byte[] SEED = filled(32, 0x42);
  private static final byte[] GENESIS_TXID = filled(32, 0xAB);
  private static final byte[] NEVER_TXID = filled(32, 0xCD);
  private static final byte[] EB_HASH = filled(32, 0x0E);
  private static final byte[] EB_HASH_2 = filled(32, 0x1E);
  private static final long ANNOUNCE = 100;
  private static final long START = 1_170_000;
  private static final long FEE = 170_000;

  /** The cap on classified inputs — the gate must not walk an unbounded missing set. */
  private static final int CAP = 4;

  // ---- the tests -------------------------------------------------------------

  @Test
  void anAlreadyAppliedClosureEntryClassifiesItsInputsAsSpent(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      byte[] t1 = spend(List.of(ref(GENESIS_TXID, 0)), START, FEE);
      // The leading hypothesis, reproduced: EB k already folded T1, so the live base carries a
      // TOMBSTONE for G#0 and the vote path re-validates the raw closure against it.
      LedgerHandle applied =
          new LedgerHandleTxApplier(ANNOUNCE).apply(LedgerHandle.base(store), t1);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(() -> applied, LeiosEbValidatingGate.Mode.MONITOR);

      EbFoldingBlockSink.Verdict v = gate.validateForVote(ANNOUNCE, EB_HASH, List.of(t1));

      assertEquals(EbFoldingBlockSink.Verdict.Decision.BODY_ONLY, v.decision());
      assertTrue(v.reason().contains("input not found in UTxO"), v.reason());
      assertEquals("entry=0/1 missing=1 checked=1 spent=1 never=0 live=0", v.detail());
    }
  }

  @Test
  void anOutputThatNeverExistedClassifiesAsNeverSeen(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      byte[] orphan = spend(List.of(ref(NEVER_TXID, 0)), START, FEE);
      LedgerHandle base = LedgerHandle.base(store);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.MONITOR);

      EbFoldingBlockSink.Verdict v = gate.validateForVote(ANNOUNCE, EB_HASH, List.of(orphan));

      assertEquals(EbFoldingBlockSink.Verdict.Decision.BODY_ONLY, v.decision());
      assertEquals("entry=0/1 missing=1 checked=1 spent=0 never=1 live=0", v.detail());
    }
  }

  @Test
  void aMixedFailureReportsBothStates(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      byte[] t1 = spend(List.of(ref(GENESIS_TXID, 0)), START, FEE);
      LedgerHandle applied =
          new LedgerHandleTxApplier(ANNOUNCE).apply(LedgerHandle.base(store), t1);
      // One input bean already spent (tombstone), one it has never seen (absent).
      byte[] mixed = spend(List.of(ref(GENESIS_TXID, 0), ref(NEVER_TXID, 0)), 2 * START, FEE);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(() -> applied, LeiosEbValidatingGate.Mode.MONITOR);

      EbFoldingBlockSink.Verdict v = gate.validateForVote(ANNOUNCE, EB_HASH, List.of(mixed));

      assertEquals(EbFoldingBlockSink.Verdict.Decision.BODY_ONLY, v.decision());
      assertEquals("entry=0/1 missing=2 checked=2 spent=1 never=1 live=0", v.detail());
    }
  }

  @Test
  void theFailingEntrysIndexWithinTheClosureIsReported(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      // A three-entry closure whose LAST entry is the bad one: T1 and T2 chain cleanly off the
      // settled G#0, then an orphan spend fails. A 2400-entry closure must name the index, not
      // the bodies.
      byte[] t1 = spend(List.of(ref(GENESIS_TXID, 0)), START, FEE);
      byte[] t2 = spend(List.of(ref(txId(t1), 0)), START - FEE, FEE);
      byte[] orphan = spend(List.of(ref(NEVER_TXID, 0)), START, FEE);
      LedgerHandle base = LedgerHandle.base(store);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.MONITOR);

      EbFoldingBlockSink.Verdict v =
          gate.validateForVote(ANNOUNCE, EB_HASH, List.of(t1, t2, orphan));

      assertEquals("entry=2/3 missing=1 checked=1 spent=0 never=1 live=0", v.detail());
    }
  }

  @Test
  void theClassifiedInputsAreCapped(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      List<Ref> inputs = new ArrayList<>();
      for (int i = 0; i < 6; i++) {
        inputs.add(ref(NEVER_TXID, i));
      }
      byte[] many = spend(inputs, START, FEE);
      CountingSettled counting = new CountingSettled(store);
      LedgerHandle base = LedgerHandle.base(counting);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.MONITOR);

      EbFoldingBlockSink.Verdict v = gate.validateForVote(ANNOUNCE, EB_HASH, List.of(many));

      assertEquals("entry=0/1 missing=6 checked=4 spent=0 never=4 live=0", v.detail());
      assertEquals(
          6 + CAP,
          counting.lookups(),
          "phase-1 resolves all 6 inputs; the diagnostic adds at most CAP lookups on top");
    }
  }

  @Test
  void theSuccessPathPerformsNoExtraLookups(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      CountingSettled counting = new CountingSettled(store);
      LedgerHandle base = LedgerHandle.base(counting);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.MONITOR);

      byte[] good = spend(List.of(ref(GENESIS_TXID, 0)), START, FEE);
      EbFoldingBlockSink.Verdict ok = gate.validateForVote(ANNOUNCE, EB_HASH, List.of(good));
      assertEquals(EbFoldingBlockSink.Verdict.Decision.FOLD, ok.decision());
      assertEquals("", ok.detail(), "a passing closure carries no diagnostic at all");
      long onSuccess = counting.lookups();

      // The SAME shape of transaction (one input, one output), failing: exactly one extra lookup.
      counting.reset();
      byte[] orphan = spend(List.of(ref(NEVER_TXID, 0)), START, FEE);
      EbFoldingBlockSink.Verdict bad =
          gate.validateForVote(ANNOUNCE + 1, EB_HASH_2, List.of(orphan));
      assertEquals(EbFoldingBlockSink.Verdict.Decision.BODY_ONLY, bad.decision());
      assertEquals(
          onSuccess + 1,
          counting.lookups(),
          "the 3-state classification happens on the failure path only");
    }
  }

  @Test
  void aNonInputFailureStillNamesTheEntryButCarriesNoStates(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      // Inputs all resolve; the signature does not. BadInputsUTxO is not the failure, so there is
      // nothing to classify — but the entry index is still worth having.
      byte[] badWitness =
          spendSignedBy(filled(32, 0x77), List.of(ref(GENESIS_TXID, 0)), START, FEE);
      LedgerHandle base = LedgerHandle.base(store);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.MONITOR);

      EbFoldingBlockSink.Verdict v = gate.validateForVote(ANNOUNCE, EB_HASH, List.of(badWitness));

      assertEquals(EbFoldingBlockSink.Verdict.Decision.BODY_ONLY, v.decision());
      assertEquals("entry=0/1", v.detail());
    }
  }

  // ---- scaffolding -----------------------------------------------------------

  /** Counts the 3-state reads that fall through the volatile layers to the settled backing. */
  private static final class CountingSettled implements SettledStore {
    private final SettledStore delegate;
    private long lookups;

    CountingSettled(SettledStore delegate) {
      this.delegate = delegate;
    }

    long lookups() {
      return lookups;
    }

    void reset() {
      lookups = 0;
    }

    @Override
    public UtxoLookup lookup(byte[] txId, long ix) {
      lookups++;
      return delegate.lookup(txId, ix);
    }

    @Override
    public void put(byte[] txId, long ix, byte[] value, long slot) {
      delegate.put(txId, ix, value, slot);
    }

    @Override
    public void delete(byte[] txId, long ix, long slot) {
      delegate.delete(txId, ix, slot);
    }

    @Override
    public UtxoRun flush(long slot) throws IOException {
      return delegate.flush(slot);
    }

    @Override
    public long highestFlushedSlot() {
      return delegate.highestFlushedSlot();
    }
  }

  /** One transaction input as its wire pair. */
  private record Ref(byte[] txId, long index) {}

  private static Ref ref(byte[] txId, long index) {
    return new Ref(txId, index);
  }

  private static byte[] txId(byte[] standaloneTx) {
    return Blake2b.hash256(
        com.zw3rk.bean.ledger.dijkstra.DijkstraTx.decodeTransaction(standaloneTx).rawBody());
  }

  /** A tx spending {@code inputs} back to SEED's own address, minus fee, signed by SEED. */
  private static byte[] spend(List<Ref> inputs, long inCoin, long fee) {
    return spendSignedBy(SEED, inputs, inCoin, fee);
  }

  private static byte[] spendSignedBy(byte[] signer, List<Ref> inputs, long inCoin, long fee) {
    byte[] addr = enterprise(Blake2b.hash224(Ed25519.derivePublicKey(SEED)));
    byte[] rawBody = conwayShapedBody(inputs, addr, inCoin - fee, fee);
    return standaloneTx(
        rawBody,
        vkeyWitnessSet(
            Ed25519.derivePublicKey(SEED), Ed25519.sign(signer, Blake2b.hash256(rawBody))));
  }

  private static LsmUtxoStore seededBase(Path dir) throws IOException {
    byte[] addr = enterprise(Blake2b.hash224(Ed25519.derivePublicKey(SEED)));
    LsmUtxoStore s = LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY);
    s.put(GENESIS_TXID, 0, txOut(addr, START), 5);
    s.flush(5);
    return s;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] conwayShapedBody(List<Ref> inputs, byte[] address, long coin, long fee) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(inputs.size());
    for (Ref in : inputs) {
      w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }
    return w.writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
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

  private static byte[] standaloneTx(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  private static byte[] vkeyWitnessSet(byte[] vkey, byte[] signature) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(signature)
        .toByteArray();
  }

  private static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }
}
