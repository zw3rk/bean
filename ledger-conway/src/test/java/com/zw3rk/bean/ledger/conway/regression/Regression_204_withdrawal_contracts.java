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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.HardForkApplyTxErrCodec;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Regression for #204 — the remaining contracts the drain rule rests on: the live eviction path,
 * the atomic batch lookup, the structured error encoding, and the dry-run facade's resolver.
 */
class Regression_204_withdrawal_contracts {

  private static final long FUNDED = 100_000_000L;
  private static final long CREDIT = 3_019_630L;
  private static final long FEE = 200_000L;
  private static final long INPUT_COIN = 2_000_000L;

  private static Credential key(int b) {
    // A test-ring key (HC29): what it authorises carries a real witness.
    return Credential.keyHash(MempoolTxs.keyHash(b));
  }

  private static byte[] rewardAccount(int b) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    System.arraycopy(MempoolTxs.keyHash(b), 0, a, 1, 28);
    return a;
  }

  private static byte[] txId(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Input input(int b) {
    return new Transaction.Input(txId(b), 0);
  }

  private static Transaction withdrawal(
      int id, Transaction.Input in, byte[] account, long declared) {
    byte[] outAddr = new byte[29];
    outAddr[0] = 0x60;
    return new Transaction(
        txId(id),
        List.of(in),
        List.of(
            new Transaction.Output(outAddr, Transaction.Value.ada(INPUT_COIN + declared - FEE))),
        FEE,
        declared,
        0L,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1, // current_treasury_value: none (0 would declare one, G3)
        List.of(),
        List.of(new Transaction.Withdrawal(account, declared)));
  }

  private static Mempool.Tx tx(int id, Transaction.Input in, byte[] account, long declared) {
    return MempoolTxs.signedOf(withdrawal(id, in, account, declared));
  }

  private static Map<Transaction.Input, UtxoEntry> baseWith(Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (Transaction.Input in : inputs) {
      base.put(in, new UtxoEntry(INPUT_COIN, null, MultiAsset.EMPTY));
    }
    return base;
  }

  private static LedgerState stateWith(int accountByte, long balance) {
    LedgerState ls = new LedgerState();
    ls.seedDelegations(Map.of(key(accountByte), new byte[28]));
    if (balance != 0L) {
      ls.seedRewards(Map.of(key(accountByte), balance));
    }
    return ls;
  }

  // -----------------------------------------------------------------------------------------
  // The incident itself, through the live eviction path — not a bare validator call.
  // -----------------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "(−) a reward credit evicts the held withdrawal on the next revalidate — the incident")
  void rewardCreditEvictsTheHeldWithdrawalOnRevalidate() {
    LedgerState ls = stateWith(0xAA, FUNDED);
    Mempool mempool = new Mempool(baseWith(input(0x01)), new ProtocolParams(0, 0), 0, 1 << 20);
    mempool.setRewardAccounts(ls);

    // Admitted while it drains the account exactly — correct at the time.
    assertTrue(mempool.add(tx(0x11, input(0x01), rewardAccount(0xAA), FUNDED)));
    assertEquals(1, mempool.size());

    // The epoch boundary credits the account. The held transaction now declares less than the
    // account holds, so forging it produces the block mainnet rejected as 13782439.
    ls.seedRewards(Map.of(key(0xAA), FUNDED + CREDIT));
    mempool.revalidate();

    assertEquals(
        0,
        mempool.size(),
        "the held withdrawal no longer drains its account and must be evicted, not forged");
  }

  @Test
  @DisplayName("(+) an untouched account leaves the held withdrawal in place")
  void untouchedAccountKeepsTheHeldWithdrawal() {
    LedgerState ls = stateWith(0xAB, FUNDED);
    Mempool mempool = new Mempool(baseWith(input(0x02)), new ProtocolParams(0, 0), 0, 1 << 20);
    mempool.setRewardAccounts(ls);
    assertTrue(mempool.add(tx(0x12, input(0x02), rewardAccount(0xAB), FUNDED)));

    mempool.revalidate();

    assertEquals(1, mempool.size(), "revalidation must not evict a still-correct withdrawal");
  }

  // -----------------------------------------------------------------------------------------
  // Capacity eviction: the candidate must be judged against the survivors, not the evicted.
  // -----------------------------------------------------------------------------------------

  /** A deterministic signing key whose hash owns the reward account the eviction tests drain. */
  private static final byte[] SEED = new byte[32];

  static {
    Arrays.fill(SEED, (byte) 0x5E);
  }

  private static byte[] signerHash() {
    return Blake2b.hash224(Ed25519.derivePublicKey(SEED));
  }

  /** The testnet reward address (CIP-19 type 14) of {@link #signerHash}. */
  private static byte[] signerRewardAccount() {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    System.arraycopy(signerHash(), 0, a, 1, 28);
    return a;
  }

  /**
   * A fully-witnessed standalone Conway tx: body bytes first, txId = blake2b-256 of them, then a
   * vkey witness over that id — what the production {@link Mempool#admit} path decodes and what the
   * withdrawal's own key-hash credential must sign for.
   */
  private static byte[] signedWithdrawal(int inputByte, long declared) {
    byte[] body = withdrawalBody(inputByte, declared, signerRewardAccount());
    byte[] txIdOfBody = Blake2b.hash256(body);
    byte[] witnesses =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(Ed25519.derivePublicKey(SEED))
            .writeBytes(Ed25519.sign(SEED, txIdOfBody))
            .toByteArray();
    return new com.zw3rk.bean.cbor.CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(witnesses)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /** A reward-account view that counts lookups, and can be armed to throw on the next one. */
  private static final class CountingView implements RewardAccountView {
    private final LedgerState delegate;
    int lookups;
    boolean throwNext;

    CountingView(LedgerState delegate) {
      this.delegate = delegate;
    }

    @Override
    public Accounts lookup(java.util.Collection<Credential> credentials) {
      lookups++;
      if (throwNext) {
        throw new IllegalStateException("reward-account resolution failed");
      }
      return delegate.lookup(credentials);
    }

    @Override
    public long accountsVersion() {
      return delegate.accountsVersion();
    }
  }

  /** A LedgerState registering {@link #signerHash} with {@code balance}. */
  private static LedgerState signerStateWith(long balance) {
    LedgerState ls = new LedgerState();
    Credential c = Credential.keyHash(signerHash());
    ls.seedDelegations(Map.of(c, new byte[28]));
    if (balance != 0L) {
      ls.seedRewards(Map.of(c, balance));
    }
    return ls;
  }

  @Test
  @DisplayName("(\u2212) a candidate may not rely on a drain by a transaction the eviction removes")
  void candidateCannotRelyOnAnEvictedDrainer() {
    CountingView view = new CountingView(signerStateWith(FUNDED));
    byte[] drainer = signedWithdrawal(0x03, FUNDED);
    byte[] follower = signedWithdrawal(0x04, 0L);
    // A budget that fits one but not both, so the second admission goes through admitWithEviction —
    // the survivor-replay path — instead of being refused outright by add()'s budget short-circuit.
    Mempool mempool =
        new Mempool(
            baseWith(input(0x03), input(0x04)),
            new ProtocolParams(0, 0, 0, 0, 16_384),
            0,
            drainer.length + follower.length - 1);
    mempool.setRewardAccounts(view);

    Mempool.Result drainerResult = mempool.admit(drainer);
    assertInstanceOf(
        Mempool.Accepted.class,
        drainerResult,
        "the drainer is admitted while funded: " + drainerResult);
    int lookupsAfterDrainer = view.lookups;

    // The follower withdraws 0, correct ONLY while the drainer is held. Admitting it evicts the
    // drainer for capacity, so the account is funded again and 0 no longer drains it.
    Mempool.Result result = mempool.admit(follower);

    assertInstanceOf(
        Mempool.Rejected.class,
        result,
        "a candidate judged against transactions the same admission evicts is not admissible");
    assertTrue(
        view.lookups > lookupsAfterDrainer,
        "the eviction path must actually resolve accounts for the survivor set — without that this"
            + " test would be vacuous");
    assertEquals(
        1, mempool.size(), "the held set is unchanged: the drainer stays, nothing replaces it");
  }

  @Test
  @DisplayName(
      "(\u2212) a reward-account view that throws mid-eviction leaves the mempool untouched")
  void throwingViewDuringEvictionPreservesState() {
    CountingView view = new CountingView(signerStateWith(FUNDED));
    byte[] first = signedWithdrawal(0x05, FUNDED);
    byte[] second = signedWithdrawal(0x06, 0L);
    Mempool mempool =
        new Mempool(
            baseWith(input(0x05), input(0x06)),
            new ProtocolParams(0, 0, 0, 0, 16_384),
            0,
            first.length + second.length - 1);
    mempool.setRewardAccounts(view);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(first));

    List<Mempool.Tx> heldBefore = mempool.snapshot();
    assertEquals(1, heldBefore.size());
    byte[] heldIdBefore = heldBefore.get(0).transaction().txId();

    // The eviction path swaps in a scratch overlay BEFORE resolving accounts, so a throw here would
    // strand the mempool on that scratch state unless the failure path restores it.
    view.throwNext = true;
    assertInstanceOf(
        Mempool.Rejected.class, mempool.admit(second), "an unresolvable candidate is rejected");

    List<Mempool.Tx> heldAfter = mempool.snapshot();
    assertEquals(1, heldAfter.size(), "the held set is exactly as it was");
    assertArrayEquals(
        heldIdBefore,
        heldAfter.get(0).transaction().txId(),
        "and it is the SAME transaction — a rejection must be state-preserving");

    // With the view healthy again the mempool still works normally: `second` withdraws 0 from an
    // account holding FUNDED, so it is rejected on the DRAIN RULE.
    //
    // Note what this does NOT prove. A retry under capacity pressure builds a FRESH scratch from
    // validationBase before validating, so it reaches this same verdict whether or not `working`
    // was restored — the rejection reason cannot discriminate. Restoration of the working overlay
    // is pinned decisively, via the package-private resolvesInWorking seam, by
    // Regression_204_eviction_rollback_restores_working; this test covers the held map only.
    view.throwNext = false;
    assertInstanceOf(Mempool.Rejected.class, mempool.admit(second), "the rule still runs after");
    assertEquals(1, mempool.size(), "and the held set is still the untouched original");
  }

  // -----------------------------------------------------------------------------------------
  // The batch lookup is one atomic resolution over the whole union.
  // -----------------------------------------------------------------------------------------

  @Test
  @DisplayName("lookup() resolves the whole credential union in one snapshot, at one version")
  void lookupResolvesTheUnionAtOneInstant() {
    LedgerState ls = stateWith(0xB0, FUNDED);
    ls.seedDelegations(Map.of(key(0xB1), new byte[28]));
    ls.seedRewards(Map.of(key(0xB1), 7L));

    RewardAccountView.Accounts snapshot =
        ls.lookup(List.of(key(0xB0), key(0xB1), key(0xB2))); // 0xB2 unregistered

    assertTrue(snapshot.covers(key(0xB0)) && snapshot.covers(key(0xB1)), "both registered");
    assertTrue(snapshot.covers(key(0xB2)), "resolved, even though unregistered");
    assertEquals(FUNDED, snapshot.balanceOf(key(0xB0)));
    assertEquals(7L, snapshot.balanceOf(key(0xB1)));
    assertFalse(snapshot.isRegistered(key(0xB2)));
    assertEquals(ls.accountsVersion(), snapshot.version(), "the snapshot names its own instant");

    // A later change does not retro-alter the snapshot: it is a value, not a view.
    ls.seedRewards(Map.of(key(0xB0), 1L));
    assertEquals(
        FUNDED, snapshot.balanceOf(key(0xB0)), "an atomic snapshot never shifts underfoot");
  }

  // -----------------------------------------------------------------------------------------
  // Structured errors on the wire — LEDGER tags 8 and 9.
  // -----------------------------------------------------------------------------------------

  @Test
  @DisplayName("IncompleteWithdrawals round-trips through LEDGER tag 9 with its payload intact")
  void incompleteWithdrawalsRoundTripsAtLedgerTag9() {
    ConwayApplyTxErr.IncompleteWithdrawals original =
        new ConwayApplyTxErr.IncompleteWithdrawals(
            List.of(
                new ConwayApplyTxErr.IncompleteWithdrawals.Mismatch(
                    rewardAccount(0xAA), 30_817_759L, 33_837_389L)));
    byte[] cbor = HardForkApplyTxErrCodec.encode(original);

    // The wire tag is what a stock node's decoder switches on.
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(1, r.readArrayHeader(), "encodeEitherMismatch Right");
    assertEquals(2, r.readArrayHeader(), "encodeNS");
    assertEquals(HardForkApplyTxErrCodec.CONWAY_ERA_INDEX, r.readUInt());
    assertEquals(1, r.readArrayHeader(), "ApplyTxError => 1 failure");
    assertEquals(2, r.readArrayHeader());
    assertEquals(9, r.readUInt(), "ConwayIncompleteWithdrawals is LEDGER Sum 9");

    // …and the payload survives the trip, so a client learns WHICH account and by how much.
    ConwayApplyTxErr.IncompleteWithdrawals decoded =
        assertInstanceOf(
            ConwayApplyTxErr.IncompleteWithdrawals.class,
            HardForkApplyTxErrCodec.decodeFirst(cbor).orElseThrow());
    assertEquals(1, decoded.withdrawals().size());
    assertArrayEquals(rewardAccount(0xAA), decoded.withdrawals().get(0).rewardAccount());
    assertEquals(30_817_759L, decoded.withdrawals().get(0).supplied(), "supplied = declared");
    assertEquals(33_837_389L, decoded.withdrawals().get(0).expected(), "expected = live balance");
  }

  @Test
  @DisplayName(
      "WithdrawalsMissingAccounts round-trips through LEDGER tag 8 with its payload intact")
  void missingAccountsRoundTripsAtLedgerTag8() {
    ConwayApplyTxErr.WithdrawalsMissingAccounts original =
        new ConwayApplyTxErr.WithdrawalsMissingAccounts(
            List.of(
                new ConwayApplyTxErr.WithdrawalsMissingAccounts.Entry(rewardAccount(0xBB), 5L)));
    byte[] cbor = HardForkApplyTxErrCodec.encode(original);

    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(1, r.readArrayHeader());
    assertEquals(2, r.readArrayHeader());
    assertEquals(HardForkApplyTxErrCodec.CONWAY_ERA_INDEX, r.readUInt());
    assertEquals(1, r.readArrayHeader());
    assertEquals(2, r.readArrayHeader());
    assertEquals(8, r.readUInt(), "ConwayWithdrawalsMissingAccounts is LEDGER Sum 8");

    ConwayApplyTxErr.WithdrawalsMissingAccounts decoded =
        assertInstanceOf(
            ConwayApplyTxErr.WithdrawalsMissingAccounts.class,
            HardForkApplyTxErrCodec.decodeFirst(cbor).orElseThrow());
    assertEquals(1, decoded.withdrawals().size());
    assertArrayEquals(rewardAccount(0xBB), decoded.withdrawals().get(0).rewardAccount());
    assertEquals(5L, decoded.withdrawals().get(0).declared());
  }

  // -----------------------------------------------------------------------------------------
  // The dry-run facade's reward-account resolver contract.
  // -----------------------------------------------------------------------------------------

  /** Records every invocation so the batching contract can be asserted. */
  private static final class RecordingResolver implements LedgerDryRun.RewardAccountResolver {
    final List<List<byte[]>> calls = new ArrayList<>();
    private final List<OptionalLong> answers;
    private final boolean mutateInput;

    RecordingResolver(List<OptionalLong> answers, boolean mutateInput) {
      this.answers = answers;
      this.mutateInput = mutateInput;
    }

    @Override
    public List<OptionalLong> resolve(List<byte[]> rewardAccounts) {
      calls.add(rewardAccounts);
      if (mutateInput) {
        for (byte[] a : rewardAccounts) {
          Arrays.fill(a, (byte) 0x00); // a hostile or buggy resolver scribbling on its argument
        }
      }
      return answers;
    }
  }

  /**
   * A standalone Conway tx CBOR spending one input and withdrawing 0 from each {@code accounts}.
   */
  private static byte[] standaloneWithdrawing(byte[]... accounts) {
    return standaloneTx(0x40, 0L, accounts);
  }

  /**
   * A standalone Conway tx CBOR spending {@code input(inputByte)} and withdrawing {@code declared}
   * from each of {@code accounts} — the shape the production {@link Mempool#admit} path decodes.
   */
  private static byte[] standaloneTx(int inputByte, long declared, byte[]... accounts) {
    return new com.zw3rk.bean.cbor.CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(withdrawalBody(inputByte, declared, accounts))
        .writeEncoded(new com.zw3rk.bean.cbor.CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /** Just the Conway tx_body map: inputs, one output, fee, and the withdrawals at key 5. */
  private static byte[] withdrawalBody(int inputByte, long declared, byte[]... accounts) {
    com.zw3rk.bean.cbor.CborWriter body = new com.zw3rk.bean.cbor.CborWriter();
    body.writeMapHeader(4);
    body.writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(txId(inputByte))
        .writeUInt(0);
    byte[] outAddress = new byte[29];
    outAddress[0] = 0x60;
    body.writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(outAddress)
        .writeUInt(1)
        .writeUInt(INPUT_COIN + declared - FEE);
    body.writeUInt(2).writeUInt(FEE);
    body.writeUInt(5).writeMapHeader(accounts.length);
    for (byte[] account : accounts) {
      body.writeBytes(account).writeUInt(declared);
    }
    return body.toByteArray();
  }

  private static LedgerDryRun.Request dryRun(
      byte[] standaloneTx, LedgerDryRun.RewardAccountResolver resolver) {
    return new LedgerDryRun.Request(
        standaloneTx,
        ref -> java.util.Optional.empty(), // no input resolves: an UNRESOLVED_INPUT verdict
        null,
        -1,
        null,
        OptionalLong.empty(),
        LedgerDryRun.ValidationMode.PHASE_ONE,
        resolver);
  }

  /**
   * A {@link LedgerDryRun.Request} whose single input actually RESOLVES — to a bootstrap-address
   * TxOut, which carries no payment credential and so needs no vkey witness. Without this the dry
   * run stops at {@code UNRESOLVED_INPUT} long before the withdrawal rule, and any assertion about
   * the rule's inputs is vacuous.
   */
  private static LedgerDryRun.Request dryRunWithFundedInput(
      byte[] standaloneTx, LedgerDryRun.RewardAccountResolver resolver) {
    byte[] bootstrap = new byte[29];
    bootstrap[0] = (byte) 0x80; // Byron/bootstrap header bit ⇒ no payment credential ⇒ no witness
    byte[] txOut =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(bootstrap)
            .writeUInt(1)
            .writeUInt(INPUT_COIN)
            .toByteArray();
    return new LedgerDryRun.Request(
        standaloneTx,
        ref -> java.util.Optional.of(txOut),
        null,
        -1,
        null,
        OptionalLong.empty(),
        LedgerDryRun.ValidationMode.PHASE_ONE,
        resolver);
  }

  @Test
  @DisplayName("a resolver scribbling on its argument cannot alter the credential mapping")
  void dryRunResolverCannotMutateTheAccountsItIsHanded() {
    // The account is withdrawn in full (0 from a registered, empty account), so with a correct
    // defensive copy this dry run reaches the drain rule and PASSES it.
    RecordingResolver hostile =
        new RecordingResolver(List.of(OptionalLong.of(0L)), /* mutateInput= */ true);

    // Signed by the staking key the withdrawal names — a withdrawal needs that witness, so an
    // unsigned body would stop at UTXOW and never reach the rule.
    LedgerDryRun.Outcome outcome =
        LedgerDryRun.validate(dryRunWithFundedInput(signedWithdrawal(0x07, 0L), hostile));

    assertTrue(
        hostile.calls.get(0).get(0)[0] == 0x00,
        "precondition: the resolver really did zero the array it was handed");
    assertTrue(
        outcome.accepted(),
        "the facade derives credentials from ITS OWN copies, so scribbling on the handed-out"
            + " arrays changes nothing. Handing over the live arrays instead makes the account"
            + " unparseable, the snapshot then fails to cover the withdrawal, and this becomes"
            + " INTERNAL_ERROR — outcome was: "
            + outcome.rejection()
            + " / "
            + outcome.reason());
  }

  @Test
  @DisplayName("the dry-run resolver is called ONCE with the whole account union")
  void dryRunResolverIsCalledOnceWithTheWholeUnion() {
    // Two withdrawals, two distinct accounts: a per-account callback would call twice and could
    // straddle a state change between them — the torn read the batch form exists to prevent.
    RecordingResolver resolver =
        new RecordingResolver(List.of(OptionalLong.of(0L), OptionalLong.of(0L)), false);

    LedgerDryRun.validate(
        dryRun(standaloneWithdrawing(rewardAccount(0xC1), rewardAccount(0xC2)), resolver));

    assertEquals(
        1, resolver.calls.size(), "exactly one batched resolution, never one per withdrawal");
    assertEquals(2, resolver.calls.get(0).size(), "and it carries the whole union");
  }

  @Test
  @DisplayName("a null balance element is rejected rather than read as 'unregistered'")
  void dryRunResolverNullBalanceIsRejected() {
    List<OptionalLong> withNull = new ArrayList<>();
    withNull.add(null);
    // The facade contains failures as stable Outcome values rather than leaking exception types,
    // so the contract violation surfaces as INTERNAL_ERROR — never as a rule verdict about the
    // account, which is what silently reading null as "unregistered" would have produced.
    assertEquals(
        LedgerDryRun.Rejection.INTERNAL_ERROR,
        LedgerDryRun.validate(
                dryRun(
                    standaloneWithdrawing(rewardAccount(0xC4)),
                    new RecordingResolver(withNull, false)))
            .rejection(),
        "null is not OptionalLong.empty(); guessing turns a resolver bug into a rule verdict");
  }

  @Test
  @DisplayName("contradictory answers for two addresses sharing one credential are rejected")
  void dryRunResolverConflictingAnswersAreRejected() {
    // The mainnet (0xE1) and testnet (0xE0) forms of one key hash are DIFFERENT addresses naming
    // the SAME staking credential, so two different balances for them is a contradiction.
    byte[] testnet = rewardAccount(0xC5);
    byte[] mainnet = rewardAccount(0xC5);
    mainnet[0] = (byte) 0xE1;

    assertEquals(
        LedgerDryRun.Rejection.INTERNAL_ERROR,
        LedgerDryRun.validate(
                dryRun(
                    standaloneWithdrawing(testnet, mainnet),
                    new RecordingResolver(
                        List.of(OptionalLong.of(0L), OptionalLong.of(42L)), false)))
            .rejection(),
        "one account cannot hold two balances; picking one silently would be a guess");
  }
}
