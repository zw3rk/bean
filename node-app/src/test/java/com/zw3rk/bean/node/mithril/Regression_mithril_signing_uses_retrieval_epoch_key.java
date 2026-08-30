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
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for B1 (the retrieval-offset defect that left bean registered as a mainnet Mithril
 * signer for 18 days without ever signing once). {@link MithrilSignerLoop} looked its <b>own</b>
 * key up at the signing epoch {@code C} directly; Mithril's real signer/stake retrieval offset
 * means the key + registered set actually in force at {@code C} is the one recorded {@link
 * MithrilSignerLoop#SIGNER_RETRIEVAL_OFFSET} epochs earlier ({@code C-2}, verified live against a
 * real mainnet round — see that constant's javadoc). So the old code's membership check ({@code
 * ownVk} looked up at {@code C}) never found itself in a signer set built from round {@code C-2}
 * and returned {@link MithrilSignerLoop.TickOutcome#NOT_ELIGIBLE} <b>every single tick</b>.
 *
 * <p>This seeds the keystore with two DIFFERENT deterministic keys — one for {@code C-2}, one for
 * {@code C} — and puts only the {@code C-2} key in the epoch's registered signer set (modelled on
 * {@link MithrilSignerOfflineLoopTest}'s hand-shaped {@code SignerContext} mock harness, the
 * closed-loop gate this regression extends). The pre-fix loop looks itself up at {@code C} and
 * finds nothing there ({@code NOT_ELIGIBLE}); the fixed loop looks itself up at {@code C-2} and
 * signs.
 */
final class Regression_mithril_signing_uses_retrieval_epoch_key {

  @TempDir java.nio.file.Path tempDir;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static LongFunction<byte[]> deterministicIkm(int salt) {
    return epoch -> {
      byte[] ikm = new byte[32];
      for (int i = 0; i < 32; i++) {
        ikm[i] = (byte) (epoch * 31 + i * 7 + salt);
      }
      return ikm;
    };
  }

  @Test
  void signsUsingTheRetrievalEpochsKeyNotTheSigningEpochsOwnLabel() {
    long signingEpoch = 900L;
    // Literal, not a reference to MithrilSignerLoop.SIGNER_RETRIEVAL_OFFSET: this regression must
    // still compile (and fail at RUNTIME with NOT_ELIGIBLE) against the pre-fix loop, which has no
    // such constant at all.
    long retrievalEpoch = signingEpoch - 2; // 898

    byte[] kesSeed = filled(32, 0x51);
    byte[] hotKesVkey = Sum6Kes.verificationKey(Sum6Kes.genKey(kesSeed));
    byte[] coldSk = filled(32, 0x52);
    OperationalCert opcert = OperationalCert.issue(coldSk, hotKesVkey, 1L, 0L);
    MithrilSignerKeyCustody custody =
        new MithrilSignerKeyCustody(
            Sum6Kes.serialize(Sum6Kes.genKey(kesSeed)),
            opcert,
            Ed25519.derivePublicKey(coldSk),
            "pool1retrievaloffsetregression00000000000000000000000",
            deterministicIkm(0x5a));

    // The key actually recorded under the round in force at the signing epoch (C-2) — this is the
    // ONLY key present in the epoch's registered signer set below.
    byte[] retrievalEpochVk = custody.verificationKey(retrievalEpoch);
    // The key the PRE-FIX code looked up instead (bean's own current signing-epoch label, C) —
    // deliberately a DIFFERENT deterministic key, and deliberately absent from the signer set, so
    // the old lookup finds nothing (reproducing NOT_ELIGIBLE) while the new lookup succeeds.
    byte[] signingEpochVk = custody.verificationKey(signingEpoch);
    org.junit.jupiter.api.Assertions.assertFalse(
        Arrays.equals(retrievalEpochVk, signingEpochVk),
        "the two epoch labels must key different BLS material for this regression to mean anything");

    LedgerState ledger = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, signingEpoch);
    LedgerStateTracker tracker = new LedgerStateTracker(ledger);

    try (ImmutableDb db = new ImmutableDb(tempDir.resolve("immutable"))) {
      db.append(0L, 1L, filled(32, 1), filled(90, 2), filled(10, 3));
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(
              tracker, db, 764_824_073L /* mainnet */, () -> Era.CONWAY, Optional::empty);

      // Sole signer, full stake — the epoch's registered set contains ONLY the retrieval epoch's
      // key, never the signing epoch's own label.
      List<MithrilAvk.Party> signerSet = List.of(new MithrilAvk.Party(retrievalEpochVk, 1_000L));
      SignerAggregatorClient.ProtocolParams params =
          new SignerAggregatorClient.ProtocolParams(1, 8, 0.99);

      SignerAggregatorClient aggregator =
          new SignerAggregatorClient() {
            String registerBody;
            String signaturesBody;

            @Override
            public EpochSettings epochSettings() {
              return new EpochSettings(signingEpoch, params, List.of(), List.of());
            }

            @Override
            public AggregatorFeatures features() {
              return new AggregatorFeatures(
                  "0.1.61", List.of("MithrilStakeDistribution"), "Concatenation");
            }

            @Override
            public void registerSigner(String jsonBody) {
              this.registerBody = jsonBody;
            }

            @Override
            public SignatureOutcome registerSignatures(String jsonBody) {
              this.signaturesBody = jsonBody;
              return SignatureOutcome.ACCEPTED;
            }

            @Override
            public RegistrationRound registeredSigners(long epoch) {
              throw new UnsupportedOperationException(
                  "this regression drives a hand-shaped SignerContext, never LiveSignerContext");
            }
          };

      MithrilSignerLoop.SignerContext context =
          new MithrilSignerLoop.SignerContext() {
            @Override
            public long currentKesPeriod() {
              return 3L;
            }

            @Override
            public String cardanoDatabaseMerkleRoot(MithrilBeacon beacon) {
              throw new UnsupportedOperationException("MSD-only: no immutable digest needed");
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
                      "0102030405060708090a0b0c0d0e0f101112131415161718", "{\"k\":1,\"m\":8,\"phi_f\":0.99}"));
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
          MithrilSignerLoop.TickOutcome.SIGNED,
          loop.tick(),
          "the signer must key its OWN membership lookup off the retrieval epoch (C-2), where its"
              + " key actually is — not the signing epoch's own label (C), where the pre-fix loop"
              + " looked and found nothing (NOT_ELIGIBLE) every single tick");
    }
  }
}
