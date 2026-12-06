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
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;

/**
 * P2-B (+ / - / regression): speculative {@code TICK} forging at a single epoch boundary.
 *
 * <p>When a {@link TickedLedgerView.Source} is wired, the first block of epoch {@code E + 1} packs
 * safe transactions against the ticked post-boundary view instead of forcing an {@code NDC-B22}
 * empty body. Any missing view, unknown governance outcome, or multi-epoch jump fails closed to the
 * exact {@code NDC-B22} empty-body rule, and governance proposals/votes (plus their UTxO
 * descendants) are conservatively withheld.
 */
final class SpeculativeTickForgingTest {

  private static final long EPOCH_LENGTH = 100L;
  private static final long STATE_EPOCH = 4L;
  private static final long BOUNDARY = (STATE_EPOCH + 1) * EPOCH_LENGTH;
  private static final ProtocolParams PARAMS = new ProtocolParams(0, 0);
  private static final BlockPacker.Limits UNLIMITED = new BlockPacker.Limits(1 << 20, 0, 0);

  private static final byte[] A = plainTx(filled(32, 0x01));
  private static final byte[] B = plainTx(filled(32, 0x02));

  /** (+) Boundary slot with a complete ticked source packs normal + withdrawal txs without empty body. */
  @Test
  void boundarySlotWithTickedSourcePacksNormalAndWithdrawalTxsWithoutBoundaryEmpty() {
    byte[] stakeSk = filled(32, 0x55);
    byte[] stakePk = Ed25519.derivePublicKey(stakeSk);
    byte[] stakeHash = Blake2b.hash224(stakePk);
    Credential rewardCred = Credential.keyHash(stakeHash);
    byte[] rewardAddr = rewardAddress(stakeHash);
    byte[] withdrawTx = withdrawalTx(filled(32, 0x03), rewardAddr, 1_000L, 6_000L, stakeSk, stakePk);

    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] raw : List.of(A, withdrawTx)) {
      for (Transaction.Input in : Mempool.Tx.decode(raw).transaction().readInputs()) {
        tip.put(in, UtxoEntry.ofCoin(5_000L));
      }
    }
    Mempool mempool = new Mempool(tip, PARAMS, -1, 1 << 20);
    mempool.setProtocolMajor(10);
    mempool.setEpochOfSlot(slot -> slot / EPOCH_LENGTH);
    mempool.setLedgerEpochSource(() -> STATE_EPOCH);
    // Pre-boundary reward view has 1_000 (admitted under pre-boundary balance or updated at tick);
    // give the pre-boundary view 1_000 so admission succeeds, and the ticked view 1_000 as well
    // while verifying the ticked view's accounts are consulted on boundary forge.
    RewardAccountView preView = fixedAccounts(Map.of(rewardCred, 1_000L), 1L);
    mempool.setDRepDelegations(ignored -> true);
    mempool.setRewardAccounts(preView);
    Mempool.Result rA = mempool.admit(A);
    assertTrue(rA instanceof Mempool.Accepted, "fixture A: " + rA);
    Mempool.Result rW = mempool.admit(withdrawTx);
    assertTrue(rW instanceof Mempool.Accepted, "fixture withdrawTx: " + rW);

    AtomicInteger tickedCalls = new AtomicInteger();
    TickedLedgerView.Source tickedSource =
        sourceOf(
            STATE_EPOCH,
            req -> {
              tickedCalls.incrementAndGet();
              RewardAccountView.Accounts tickedAccounts =
                  new RewardAccountView.Accounts(
                      Set.of(rewardCred), Map.of(rewardCred, 1_000L), 2L, Set.of());
              return Optional.of(
                  new TickedLedgerView(
                      STATE_EPOCH,
                      STATE_EPOCH + 1,
                      tickedAccounts,
                      CertState.EMPTY,
                      Map.of(),
                      OptionalLong.of(10_000_000L),
                      false,
                      Set.of(),
                      true));
            });

    LongFunction<List<RawTx>> supplier =
        supplier(mempool, UNLIMITED, new AtomicReference<>(), tickedSource);
    List<RawTx> body = supplier.apply(BOUNDARY);

    assertEquals(1, tickedCalls.get(), "speculative TICK queried the ticked source once");
    assertEquals(2, body.size(), "both plain transfer and withdrawal tx are packed at boundary");
    assertEquals(
        0L,
        mempool.registrationRefusals().boundaryEmptyBodies(),
        "no NDC-B22 boundaryEmpty recorded when speculative TICK succeeds");
  }

  /**
   * (+) ZD126: the speculative-TICK request covers the stake credentials its certificates are
   * judged against, not just withdrawals. A registration-only transaction (no withdrawal, no
   * deposit, no account read) is packed at the boundary once the ticked view covers its
   * credential. Before the fix the request carried only withdrawals, direct deposits and account
   * reads, so the forged block's own registration rules found no covering account state.
   */
  @Test
  void boundarySlotTickedRequestCoversStakeCertificateCredentials() {
    byte[] vHash = Blake2b.hash224(Ed25519.derivePublicKey(filled(32, 0x56)));
    Credential v = Credential.keyHash(vHash);
    byte[] regTx = regStakingTx(filled(32, 0x06), vHash);

    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] raw : List.of(A, regTx)) {
      for (Transaction.Input in : Mempool.Tx.decode(raw).transaction().readInputs()) {
        tip.put(in, UtxoEntry.ofCoin(5_000L));
      }
    }
    Mempool mempool = new Mempool(tip, PARAMS, -1, 1 << 20);
    mempool.setProtocolMajor(10);
    mempool.setEpochOfSlot(slot -> slot / EPOCH_LENGTH);
    mempool.setLedgerEpochSource(() -> STATE_EPOCH);
    mempool.setDRepDelegations(ignored -> true);
    mempool.setRewardAccounts(fixedAccounts(Map.of(), 1L));
    Mempool.Result rA = mempool.admit(A);
    assertTrue(rA instanceof Mempool.Accepted, "fixture A: " + rA);
    Mempool.Result rReg = mempool.admit(regTx);
    assertTrue(rReg instanceof Mempool.Accepted, "fixture regTx: " + rReg);

    AtomicReference<TickedLedgerView.Request> seen = new AtomicReference<>();
    TickedLedgerView.Source tickedSource =
        sourceOf(
            STATE_EPOCH,
            req -> {
              seen.set(req);
              // V is not yet registered at the boundary: covered, with no balance.
              RewardAccountView.Accounts tickedAccounts =
                  new RewardAccountView.Accounts(Set.of(v), Map.of(), 2L, Set.of());
              return Optional.of(
                  new TickedLedgerView(
                      STATE_EPOCH,
                      STATE_EPOCH + 1,
                      tickedAccounts,
                      CertState.EMPTY,
                      Map.of(),
                      OptionalLong.of(10_000_000L),
                      false,
                      Set.of(),
                      true));
            });

    LongFunction<List<RawTx>> supplier =
        supplier(mempool, UNLIMITED, new AtomicReference<>(), tickedSource);
    List<RawTx> body = supplier.apply(BOUNDARY);

    assertTrue(
        seen.get() != null && seen.get().rewardCredentials().contains(v),
        "the ticked request must cover the stake credential the certificate is judged against");
    assertEquals(2, body.size(), "plain transfer and registration tx are packed at boundary");
    assertEquals(
        0L,
        mempool.registrationRefusals().boundaryEmptyBodies(),
        "speculative TICK succeeded so boundaryEmpty remains 0");
  }

  /** (−) When tickedSource returns Optional.empty(), fail closed to NDC-B22 empty body. */
  @Test
  void boundarySlotFailsClosedWhenTickedSourceReturnsEmpty() {
    Mempool mempool = held(new AtomicLong(STATE_EPOCH));
    LongFunction<List<RawTx>> supplier =
        supplier(
            mempool, UNLIMITED, new AtomicReference<>(), sourceOf(STATE_EPOCH, req -> Optional.empty()));

    List<RawTx> body = supplier.apply(BOUNDARY);

    assertTrue(body.isEmpty(), "empty ticked view must fail closed to NDC-B22 empty body");
    assertEquals(1L, mempool.registrationRefusals().boundaryEmptyBodies());
    assertEquals(2, mempool.size(), "held txs remain in mempool");
  }

  /** (−) When governanceInputs=true and governanceOutcome=false, fail closed to NDC-B22 empty body. */
  @Test
  void boundarySlotFailsClosedWhenGovernanceOutcomeUnknown() {
    Mempool mempool = held(new AtomicLong(STATE_EPOCH));
    TickedLedgerView.Source unknownGov =
        sourceOf(
            STATE_EPOCH,
            req ->
                Optional.of(
                    new TickedLedgerView(
                        STATE_EPOCH,
                        STATE_EPOCH + 1,
                        new RewardAccountView.Accounts(Set.of(), Map.of(), 1L, Set.of()),
                        CertState.EMPTY,
                        Map.of(),
                        OptionalLong.empty(),
                        true,
                        Set.of(),
                        false)));

    LongFunction<List<RawTx>> supplier =
        supplier(mempool, UNLIMITED, new AtomicReference<>(), unknownGov);
    List<RawTx> body = supplier.apply(BOUNDARY);

    assertTrue(body.isEmpty(), "unknown governance outcome must fail closed");
    assertEquals(1L, mempool.registrationRefusals().boundaryEmptyBodies());
  }

  /** (−) Multi-epoch jump (forgeEpoch = ledgerEpoch + 2) fails closed without calling tickedSource. */
  @Test
  void boundarySlotFailsClosedOnMultiEpochJump() {
    Mempool mempool = held(new AtomicLong(STATE_EPOCH));
    AtomicInteger calls = new AtomicInteger();
    TickedLedgerView.Source source =
        sourceOf(
            STATE_EPOCH,
            req -> {
              calls.incrementAndGet();
              return Optional.empty();
            });

    LongFunction<List<RawTx>> supplier =
        supplier(mempool, UNLIMITED, new AtomicReference<>(), source);
    List<RawTx> body = supplier.apply((STATE_EPOCH + 2) * EPOCH_LENGTH);

    assertTrue(body.isEmpty(), "multi-epoch jump must fail closed to NDC-B22 empty body");
    assertEquals(0, calls.get(), "tickedSource must not be invoked on multi-epoch jump");
    assertEquals(1L, mempool.registrationRefusals().boundaryEmptyBodies());
  }

  /**
   * (−) Governance vote tx and its UTxO child are conservatively withheld at the boundary while a
   * safe transfer in the same mempool is packed.
   */
  @Test
  void boundarySlotWithholdsGovernanceVoteAndItsDependentsWhilePackingSafeTxs() {
    // Also directly verify a voting_procedures tx is classified as governance-bearing.
    assertTrue(
        ProducerWiring.carriesGovernanceForSpeculativeTick(
            Mempool.Tx.decode(voteTx(filled(32, 0x05)))),
        "voting_procedures tx must be withheld on speculative TICK");

    byte[] drepSk = filled(32, 0x77);
    byte[] drepPk = Ed25519.derivePublicKey(drepSk);
    byte[] drepHash = Blake2b.hash224(drepPk);
    byte[] govTxBytes = regDRepTx(filled(32, 0x04), drepSk, drepPk, drepHash);
    byte[] govTxId = Mempool.Tx.decode(govTxBytes).transaction().txId();
    byte[] childTxBytes = signedPlainTx(govTxId, drepSk, drepPk);

    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] raw : List.of(A, govTxBytes)) {
      for (Transaction.Input in : Mempool.Tx.decode(raw).transaction().readInputs()) {
        tip.put(in, UtxoEntry.ofCoin(5_000L));
      }
    }
    Mempool mempool = new Mempool(tip, PARAMS, -1, 1 << 20);
    mempool.setProtocolMajor(10);
    mempool.setEpochOfSlot(slot -> slot / EPOCH_LENGTH);
    mempool.setLedgerEpochSource(() -> STATE_EPOCH);
    Mempool.Result rA = mempool.admit(A);
    assertTrue(rA instanceof Mempool.Accepted, "fixture A: " + rA);
    Mempool.Result rGov = mempool.admit(govTxBytes);
    assertTrue(rGov instanceof Mempool.Accepted, "fixture govTx: " + rGov);
    Mempool.Result rChild = mempool.admit(childTxBytes);
    assertTrue(rChild instanceof Mempool.Accepted, "fixture childTx: " + rChild);

    TickedLedgerView.Source tickedSource =
        sourceOf(
            STATE_EPOCH,
            req ->
                Optional.of(
                    new TickedLedgerView(
                        STATE_EPOCH,
                        STATE_EPOCH + 1,
                        new RewardAccountView.Accounts(Set.of(), Map.of(), 2L, Set.of()),
                        CertState.EMPTY,
                        Map.of(),
                        OptionalLong.of(10_000_000L),
                        false,
                        Set.of(),
                        true)));

    LongFunction<List<RawTx>> supplier =
        supplier(mempool, UNLIMITED, new AtomicReference<>(), tickedSource);
    List<RawTx> body = supplier.apply(BOUNDARY);

    assertEquals(1, body.size(), "only the safe plain transfer is packed; gov tx + child withheld");
    assertEquals(
        0L,
        mempool.registrationRefusals().boundaryEmptyBodies(),
        "speculative TICK succeeded so boundaryEmpty remains 0");
    assertEquals(3, mempool.size(), "withheld gov tx and child stay in the mempool");
    assertFalse(
        Arrays.equals(Blake2b.hash256(body.get(0).body()), govTxId),
        "governance tx was not packed");
  }

  // ── harness ───────────────────────────────────────────────────────────────────────────────────

  private static TickedLedgerView.Source sourceOf(
      long currentEpoch, Function<TickedLedgerView.Request, Optional<TickedLedgerView>> fn) {
    return new TickedLedgerView.Source() {
      @Override
      public long currentEpoch() {
        return currentEpoch;
      }

      @Override
      public Optional<TickedLedgerView> tickedView(TickedLedgerView.Request request) {
        return fn.apply(request);
      }

      @Override
      public Set<String> poolsChangedAtBoundary(long epoch) {
        return Set.of();
      }
    };
  }

  private static LongFunction<List<RawTx>> supplier(
      Mempool mempool,
      BlockPacker.Limits limits,
      AtomicReference<List<Mempool.Tx>> capturedEbOverflow,
      TickedLedgerView.Source tickedSource) {
    return ProducerWiring.productionForgeBodySupplier(
        mempool,
        new AtomicBoolean(),
        () -> limits,
        () -> 10,
        null,
        null,
        capturedEbOverflow,
        new AtomicReference<>(ForgeTelemetrySink.DIRECT),
        null,
        null,
        null,
        tickedSource);
  }

  private static Mempool held(AtomicLong ledgerEpoch) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] raw : List.of(A, B)) {
      for (Transaction.Input in : Mempool.Tx.decode(raw).transaction().readInputs()) {
        tip.put(in, UtxoEntry.ofCoin(5_000L));
      }
    }
    Mempool mempool = new Mempool(tip, PARAMS, -1, 1 << 20);
    mempool.setProtocolMajor(10);
    mempool.setEpochOfSlot(slot -> slot / EPOCH_LENGTH);
    mempool.setLedgerEpochSource(ledgerEpoch::get);
    for (byte[] raw : List.of(A, B)) {
      Mempool.Result admitted = mempool.admit(raw);
      assertTrue(admitted instanceof Mempool.Accepted, "fixture: admitted: " + admitted);
    }
    return mempool;
  }

  private static RewardAccountView fixedAccounts(Map<Credential, Long> balances, long version) {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(java.util.Collection<Credential> credentials) {
        return new Accounts(Set.copyOf(credentials), Map.copyOf(balances), version, Set.of());
      }

      @Override
      public long accountsVersion() {
        return version;
      }
    };
  }

  private static byte[] rewardAddress(byte[] keyHash28) {
    byte[] addr = new byte[29];
    addr[0] = (byte) 0xe0; // reward key-hash, testnet
    System.arraycopy(keyHash28, 0, addr, 1, 28);
    return addr;
  }

  private static byte[] plainTx(byte[] inputId) {
    CborWriter body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(5_000)
            .writeUInt(2)
            .writeUInt(0);
    return wrapTx(body.toByteArray());
  }

  private static byte[] withdrawalTx(
      byte[] inputId,
      byte[] rewardAddr,
      long withdrawalCoin,
      long outputCoin,
      byte[] signerSk,
      byte[] signerPk) {
    CborWriter body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(outputCoin)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(5)
            .writeMapHeader(1)
            .writeBytes(rewardAddr)
            .writeUInt(withdrawalCoin);
    return wrapSignedTx(body.toByteArray(), signerSk, signerPk);
  }

  private static byte[] enterpriseAddress(byte[] keyHash28) {
    byte[] addr = new byte[29];
    addr[0] = (byte) 0x60; // enterprise key-hash, testnet
    System.arraycopy(keyHash28, 0, addr, 1, 28);
    return addr;
  }

  private static byte[] signedPlainTx(byte[] inputId, byte[] sk, byte[] pk) {
    CborWriter body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(5_000)
            .writeUInt(2)
            .writeUInt(0);
    return wrapSignedTx(body.toByteArray(), sk, pk);
  }

  /**
   * Plain transfer carrying a Conway stake_registration cert (tag 0, no deposit), unsigned: tag 0
   * needs no witness, so no signature is required for the certificate itself.
   */
  private static byte[] regStakingTx(byte[] inputId, byte[] stakeHash) {
    CborWriter body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(5_000)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(4) // certs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0) // stake_registration
            .writeArrayHeader(2)
            .writeUInt(0) // key hash credential
            .writeBytes(stakeHash);
    return wrapTx(body.toByteArray());
  }

  /** Plain transfer carrying a Conway RegDRep cert (tag 16, deposit 0, null anchor), signed. */
  private static byte[] regDRepTx(byte[] inputId, byte[] drepSk, byte[] drepPk, byte[] drepHash) {
    CborWriter body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(enterpriseAddress(drepHash))
            .writeUInt(1)
            .writeUInt(5_000)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(4) // certs
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(16) // reg_drep_cert
            .writeArrayHeader(2)
            .writeUInt(0) // key hash credential
            .writeBytes(drepHash)
            .writeUInt(0) // deposit = 0 (matches PARAMS)
            .writeNull(); // anchor = null
    return wrapSignedTx(body.toByteArray(), drepSk, drepPk);
  }

  /** Plain transfer carrying a Conway voting_procedures map (key 19) with one DRep vote. */
  private static byte[] voteTx(byte[] inputId) {
    CborWriter body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(5_000)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(19) // voting_procedures
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(2) // DRep key hash voter
            .writeBytes(filled(28, 0x77))
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x88))
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(1) // Yes
            .writeNull();
    return wrapTx(body.toByteArray());
  }

  private static byte[] wrapSignedTx(byte[] bodyBytes, byte[] sk, byte[] pk) {
    byte[] sig = Ed25519.sign(sk, Blake2b.hash256(bodyBytes));
    byte[] wits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(pk)
            .writeBytes(sig)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(bodyBytes)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] wrapTx(byte[] bodyBytes) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(bodyBytes)
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
