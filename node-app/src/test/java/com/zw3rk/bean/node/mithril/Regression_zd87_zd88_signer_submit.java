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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
 * ZD87: a transient 4xx (408/425/429) on {@code /register-signatures} is retried, never a terminal
 * "closed" rejection that drops the signature. ZD88: during a submit outage the legacy
 * CardanoDatabase path computes the from-genesis digest once, not on every tick.
 */
final class Regression_zd87_zd88_signer_submit {

  @TempDir java.nio.file.Path tempDir;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** Drives CardanoDatabase signing; {@code statuses[i]} is the i-th POST status (0 = ok). */
  private record Run(
      AtomicInteger posts, AtomicInteger roots, List<MithrilSignerLoop.TickOutcome> t) {}

  private Run run(int... statuses) throws Exception {
    long epoch = 950L;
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
            "pool1zd87zd88regression000000000000000000000000000000",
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
    AtomicInteger posts = new AtomicInteger();
    AtomicInteger roots = new AtomicInteger();
    try (ImmutableDb db = new ImmutableDb(tempDir.resolve("immutable"))) {
      db.append(0L, 1L, filled(32, 1), filled(90, 2), filled(10, 3));
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(
              tracker, db, 764_824_073L, () -> Era.CONWAY, Optional::empty);
      List<MithrilAvk.Party> signerSet = List.of(new MithrilAvk.Party(ownVk, 1_000L));
      SignerAggregatorClient.ProtocolParams params =
          new SignerAggregatorClient.ProtocolParams(1, 8, 0.99);
      SignerAggregatorClient aggregator =
          new SignerAggregatorClient() {
            @Override
            public EpochSettings epochSettings() {
              return new EpochSettings(epoch, params, List.of(), List.of());
            }

            @Override
            public AggregatorFeatures features() {
              return new AggregatorFeatures(
                  "0.1.61", List.of("CardanoDatabase"), "Concatenation");
            }

            @Override
            public void registerSigner(String jsonBody) {}

            @Override
            public SignatureOutcome registerSignatures(String jsonBody) throws java.io.IOException {
              int i = posts.getAndIncrement();
              int status = i < statuses.length ? statuses[i] : 0;
              if (status != 0) {
                throw new AggregatorHttpException("register-signatures -> HTTP " + status, status);
              }
              return SignatureOutcome.ACCEPTED;
            }

            @Override
            public RegistrationRound registeredSigners(long e) {
              throw new UnsupportedOperationException("not needed");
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
              roots.incrementAndGet();
              return "ab".repeat(32);
            }

            @Override
            public List<MithrilAvk.Party> registeredSignerSet(long e) {
              return signerSet;
            }

            @Override
            public Optional<MithrilSignerLoop.SeedParts> openCardanoDatabaseMessage(long e) {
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
      var outcomes = new java.util.ArrayList<MithrilSignerLoop.TickOutcome>();
      for (int i = 0; i < 1 + statuses.length + 1; i++) {
        outcomes.add(loop.tick());
      }
      return new Run(posts, roots, outcomes);
    }
  }

  @Test
  void aTooManyRequestsAnswerIsRetriedNotTerminal() throws Exception {
    Run r = run(429);
    assertEquals(MithrilSignerLoop.TickOutcome.REGISTERED, r.t().get(0));
    assertEquals(MithrilSignerLoop.TickOutcome.ERROR, r.t().get(1), "429 is retryable");
    assertEquals(MithrilSignerLoop.TickOutcome.SIGNED, r.t().get(2), "the retry signs");
    assertEquals(2, r.posts().get());
  }

  @Test
  void aBadRequestStaysTerminal() throws Exception {
    Run r = run(400);
    assertEquals(MithrilSignerLoop.TickOutcome.ALREADY_SIGNED, r.t().get(1));
    assertEquals(1, r.posts().get(), "a 400 is never re-POSTed");
  }

  @Test
  void transientStatusesAreNotClientErrors() {
    for (int s : new int[] {408, 425, 429, 500, 503}) {
      assertFalse(new AggregatorHttpException("x", s).isClientError(), "status " + s);
    }
    for (int s : new int[] {400, 404, 410, 412}) {
      assertTrue(new AggregatorHttpException("x", s).isClientError(), "status " + s);
    }
  }

  @Test
  void theDigestIsComputedOnceAcrossASubmitOutage() throws Exception {
    Run r = run(503, 503, 503);
    assertEquals(4, r.posts().get(), "three failed POSTs then the success");
    assertEquals(1, r.roots().get(), "one from-genesis digest for the whole outage");
    assertEquals(MithrilSignerLoop.TickOutcome.SIGNED, r.t().get(4));
  }
}
