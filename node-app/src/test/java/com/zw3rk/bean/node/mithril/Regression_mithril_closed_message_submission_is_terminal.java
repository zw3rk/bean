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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ImmutableDb;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression: a closed-message submission (a {@code 4xx} — the aggregator has definitively
 * rejected {@code /register-signatures}, e.g. the message is already closed or superseded) must be
 * treated as <b>terminal</b>, never retried. Before this fix the loop only set its dedupe marker
 * ({@code lastSignedMsdEpoch}/{@code lastSignedImmutableFile}) <em>after</em> a successful POST, so
 * a 4xx rejection left the marker unset and the identical, already-doomed body was re-POSTed every
 * tick (every 30s) for the rest of the epoch.
 */
final class Regression_mithril_closed_message_submission_is_terminal {

  @TempDir java.nio.file.Path tempDir;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void aFourHundredOnSubmissionSetsTheDedupeMarkerAndIsNeverRetried() {
    long epoch = 950L;
    // Derived, never a literal: this test's subject is 4xx handling on submission, not the label,
    // so it must FOLLOW production rather than become a second, independently stale oracle.
    // Regression_mithril_signing_uses_retrieval_epoch_key is the one oracle for the label.
    long keyLabel = MithrilSignerLoop.signingKeyLabel(epoch);

    byte[] kesSeed = filled(32, 0x61);
    byte[] hotKesVkey = Sum6Kes.verificationKey(Sum6Kes.genKey(kesSeed));
    byte[] coldSk = filled(32, 0x62);
    OperationalCert opcert = OperationalCert.issue(coldSk, hotKesVkey, 1L, 0L);
    MithrilSignerKeyCustody custody =
        new MithrilSignerKeyCustody(
            Sum6Kes.serialize(Sum6Kes.genKey(kesSeed)),
            opcert,
            Ed25519.derivePublicKey(coldSk),
            "pool1closedmessageregression0000000000000000000000000",
            e -> {
              byte[] ikm = new byte[32];
              Arrays.fill(ikm, (byte) (e + 1));
              return ikm;
            });
    byte[] ownVk = custody.verificationKey(keyLabel);

    LedgerState ledger = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, epoch);
    LedgerStateTracker tracker = new LedgerStateTracker(ledger);

    try (ImmutableDb db = new ImmutableDb(tempDir.resolve("immutable"))) {
      db.append(0L, 1L, filled(32, 1), filled(90, 2), filled(10, 3));
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(
              tracker, db, 764_824_073L, () -> Era.CONWAY, Optional::empty);

      List<MithrilAvk.Party> signerSet = List.of(new MithrilAvk.Party(ownVk, 1_000L));
      SignerAggregatorClient.ProtocolParams params =
          new SignerAggregatorClient.ProtocolParams(1, 8, 0.99);
      AtomicInteger registerSignaturesCalls = new AtomicInteger();

      SignerAggregatorClient aggregator =
          new SignerAggregatorClient() {
            @Override
            public EpochSettings epochSettings() {
              return new EpochSettings(epoch, params, List.of(), List.of());
            }

            @Override
            public AggregatorFeatures features() {
              return new AggregatorFeatures(
                  "0.1.61", List.of("MithrilStakeDistribution"), "Concatenation");
            }

            @Override
            public void registerSigner(String jsonBody) {}

            @Override
            public SignatureOutcome registerSignatures(String jsonBody) throws java.io.IOException {
              registerSignaturesCalls.incrementAndGet();
              // The aggregator has definitively closed this message — a terminal 4xx.
              throw new AggregatorHttpException(
                  "register-signatures -> HTTP 400 : message already closed", 400);
            }

            @Override
            public RegistrationRound registeredSigners(long e) {
              throw new UnsupportedOperationException("not needed by this hand-shaped context");
            }
          };

      MithrilSignerLoop.SignerContext context =
          new MithrilSignerLoop.SignerContext() {
            @Override
            public long currentKesPeriod() {
              return 1L;
            }

            @Override
            public String cardanoDatabaseMerkleRoot(MithrilBeacon beacon) {
              throw new UnsupportedOperationException("MSD-only");
            }

            @Override
            public List<MithrilAvk.Party> registeredSignerSet(long e) {
              return signerSet;
            }

            @Override
            public Optional<MithrilSignerLoop.SeedParts> openCardanoDatabaseMessage(long e) {
              return Optional.empty();
            }

            @Override
            public Optional<MithrilSignerLoop.SeedParts> openMithrilStakeDistributionMessage(
                long e) {
              return Optional.of(
                  new MithrilSignerLoop.SeedParts(
                      "0102030405060708090a0b0c0d0e0f101112131415161718", "{}"));
            }
          };

      MithrilSignerLoop loop =
          new MithrilSignerLoop(
              observer,
              aggregator,
              custody,
              context,
              new MithrilSignerLoop.Config(Duration.ofSeconds(1), true));

      assertEquals(MithrilSignerLoop.TickOutcome.REGISTERED, loop.tick(), "first tick registers");
      assertEquals(
          MithrilSignerLoop.TickOutcome.ALREADY_SIGNED,
          loop.tick(),
          "a 4xx on submission is terminal — never ERROR, and the dedupe marker is set"
              + " immediately");
      assertEquals(1, registerSignaturesCalls.get(), "exactly one POST was attempted");

      assertEquals(
          MithrilSignerLoop.TickOutcome.ALREADY_SIGNED,
          loop.tick(),
          "the dedupe marker set by the terminal rejection prevents a third tick's re-POST");
      assertEquals(
          1,
          registerSignaturesCalls.get(),
          "the terminal rejection must never be retried — the marker stops a re-POST on the very"
              + " next tick, not just eventually");
    }
  }

  /**
   * A minimal aggregator mock for the two {@code registerSigner} classification tests below: only
   * {@code registerSigner}/{@code epochSettings}/{@code features} are exercised (registration never
   * reaches signing in either test).
   */
  private static SignerAggregatorClient registrationOnlyAggregator(
      long epoch, java.util.function.Supplier<Optional<Integer>> failWithStatus) {
    return new SignerAggregatorClient() {
      @Override
      public EpochSettings epochSettings() {
        return new EpochSettings(
            epoch, new ProtocolParams(1, 8, 0.9), List.of(), List.of());
      }

      @Override
      public AggregatorFeatures features() {
        return new AggregatorFeatures(
            "0.1.61", List.of("MithrilStakeDistribution"), "Concatenation");
      }

      @Override
      public void registerSigner(String jsonBody) throws java.io.IOException {
        Optional<Integer> status = failWithStatus.get();
        if (status.isPresent()) {
          throw new AggregatorHttpException(
              "register-signer -> HTTP " + status.get() + " : rejected", status.get());
        }
      }

      @Override
      public SignatureOutcome registerSignatures(String jsonBody) {
        throw new UnsupportedOperationException("registration-only test");
      }

      @Override
      public RegistrationRound registeredSigners(long e) {
        throw new UnsupportedOperationException("registration-only test");
      }
    };
  }

  private static MithrilSignerLoop loopRegisteringOnly(
      MithrilSignerKeyCustody custody, SignerAggregatorClient aggregator, long epoch, ImmutableDb db) {
    LedgerState ledger = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, epoch);
    LedgerStateTracker tracker = new LedgerStateTracker(ledger);
    db.append(0L, 1L, filled(32, 1), filled(90, 2), filled(10, 3));
    BeanMithrilChainObserver observer =
        new BeanMithrilChainObserver(tracker, db, 764_824_073L, () -> Era.CONWAY, Optional::empty);
    MithrilSignerLoop.SignerContext context =
        new MithrilSignerLoop.SignerContext() {
          @Override
          public long currentKesPeriod() {
            return 1L;
          }

          @Override
          public String cardanoDatabaseMerkleRoot(MithrilBeacon beacon) {
            throw new UnsupportedOperationException("registration-only test");
          }

          @Override
          public List<MithrilAvk.Party> registeredSignerSet(long e) {
            throw new UnsupportedOperationException("registration-only test");
          }

          @Override
          public Optional<MithrilSignerLoop.SeedParts> openCardanoDatabaseMessage(long e) {
            return Optional.empty();
          }
        };
    return new MithrilSignerLoop(
        observer,
        aggregator,
        custody,
        context,
        new MithrilSignerLoop.Config(Duration.ofSeconds(1), true));
  }

  private static MithrilSignerKeyCustody freshCustody(int seedByte) {
    byte[] kesSeed = filled(32, seedByte);
    byte[] hotKesVkey = Sum6Kes.verificationKey(Sum6Kes.genKey(kesSeed));
    byte[] coldSk = filled(32, seedByte + 1);
    OperationalCert opcert = OperationalCert.issue(coldSk, hotKesVkey, 1L, 0L);
    return new MithrilSignerKeyCustody(
        Sum6Kes.serialize(Sum6Kes.genKey(kesSeed)),
        opcert,
        Ed25519.derivePublicKey(coldSk),
        "pool1registrationclassificationregression0000000000000",
        e -> {
          byte[] ikm = new byte[32];
          Arrays.fill(ikm, (byte) (e + 1));
          return ikm;
        });
  }

  @Test
  void aFourZeroNineOnRegistrationIsTreatedAsAlreadyRegistered() {
    // A restart mid-round re-POSTs the IDENTICAL registration the durable keystore already
    // submitted (MithrilSignerKeyStore) — the standard REST "this exact resource already exists"
    // signal (409 Conflict) must not be loud, or a routine restart would spuriously ERROR forever.
    long epoch = 960L;
    SignerAggregatorClient aggregator = registrationOnlyAggregator(epoch, () -> Optional.of(409));
    try (ImmutableDb db = new ImmutableDb(tempDir.resolve("imm409"))) {
      MithrilSignerLoop loop = loopRegisteringOnly(freshCustody(0x81), aggregator, epoch, db);
      assertEquals(
          MithrilSignerLoop.TickOutcome.REGISTERED,
          loop.tick(),
          "a 409 on an identical re-registration must be treated as already-registered, not ERROR");
    }
  }

  @Test
  void otherFourHundredsOnRegistrationStayLoud() {
    // Deliberately narrow: any 4xx OTHER than 409 must stay loud (propagate → ERROR → retried) —
    // that is how the 2026-07-20 wrong-epoch bug ("unexpected signer registration round epoch")
    // was caught in the first place, and a broader "any 4xx means already-registered" rule would
    // have silently swallowed it.
    long epoch = 961L;
    SignerAggregatorClient aggregator = registrationOnlyAggregator(epoch, () -> Optional.of(422));
    try (ImmutableDb db = new ImmutableDb(tempDir.resolve("imm422"))) {
      MithrilSignerLoop loop = loopRegisteringOnly(freshCustody(0x91), aggregator, epoch, db);
      assertEquals(
          MithrilSignerLoop.TickOutcome.ERROR,
          loop.tick(),
          "a 422 (or any other non-409 4xx) must stay loud — ERROR, retried next cycle — never"
              + " silently treated as already-registered");
    }
  }
}
