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
 * Regression for B1 (the offset defect that left bean registered as a mainnet Mithril signer for
 * weeks on end without ever signing once). This class is the <b>oracle</b> for the key label: it
 * states in literals which key the loop must load at a given signing epoch, so it must never derive
 * that label from the production helper it exists to check.
 *
 * <p><b>Two epochs are in play at signing epoch {@code C}, and they are one apart.</b> The
 * <em>round</em> in force is {@code /signers/registered/(C-2)} — that is what the aggregator's
 * {@code registered_at + 2 == signing_at} says, and what {@code current_signers} reflects. bean's
 * own key for that round is a different number: it is stored under the label bean <b>POSTed</b>
 * while the aggregator was advertising {@code C-2}, and the recording offset is {@code +1}, so that
 * label is {@code C-1}. The class and method names here are accurate — mithril-common's {@code
 * SIGNER_RETRIEVAL_OFFSET} is {@code -1}, so the "retrieval epoch" of {@code C} is {@code C-1},
 * exactly the label this test pins.
 *
 * <p><b>Both neighbouring labels have shipped, and both failed identically.</b> Until 2026-08-30
 * the loop looked its own key up at {@code C} (no offset at all). From 2026-08-30 ({@code
 * da1caba8a}) until 2026-09-22 it looked it up at {@code C-2}, having applied the round
 * relationship to the key label. Either way the membership check never found bean in the epoch's
 * signer set and the loop returned {@link MithrilSignerLoop.TickOutcome#NOT_ELIGIBLE} <b>every
 * single tick</b> — on the live mainnet producer, for weeks.
 *
 * <p>So this seeds THREE different deterministic keys — the one actually in force ({@code C-1}) and
 * a decoy under each wrong label ({@code C-2} and {@code C}) — and puts only the {@code C-1} key in
 * the epoch's registered signer set (modelled on {@link MithrilSignerOfflineLoopTest}'s hand-shaped
 * {@code SignerContext} mock harness, the closed-loop gate this regression extends). Each
 * historical mistake therefore loads a real, existing, WRONG key and fails the membership check —
 * the live failure mode — rather than merely missing the keystore.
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
    // Literals, never MithrilSignerLoop.signingKeyLabel(): this regression is the ORACLE for the
    // label, so it must state the answer independently and fail at RUNTIME (never at compile time)
    // against any loop that computes a different one — including both that actually shipped.
    long keyLabelInForce = signingEpoch - 1; // 899 — POSTed while the aggregator advertised 898
    long roundInForce = signingEpoch - 2; // 898 — a round INDEX; 2026-08-30 read it as a label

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

    // The key bean actually registered for the round in force at the signing epoch: label C-1.
    // This is the ONLY key present in the epoch's registered signer set below.
    byte[] keyInForce = custody.verificationKey(keyLabelInForce);
    // Decoy 1 — what the 2026-08-30..2026-09-22 loop loaded: the ROUND index (C-2) as a label.
    byte[] decoyAtTheRoundIndex = custody.verificationKey(roundInForce);
    // Decoy 2 — what the pre-2026-08-30 loop loaded: bean's own signing-epoch label (C).
    byte[] decoyAtTheSigningEpochsOwnLabel = custody.verificationKey(signingEpoch);
    // Both decoys EXIST and all three differ, so either historical mistake loads a real but WRONG
    // key and fails the membership check — the live failure mode — instead of merely missing the
    // keystore. That keeps the second NOT_ELIGIBLE branch, not just the first, under guard.
    org.junit.jupiter.api.Assertions.assertFalse(
        Arrays.equals(keyInForce, decoyAtTheRoundIndex)
            || Arrays.equals(keyInForce, decoyAtTheSigningEpochsOwnLabel)
            || Arrays.equals(decoyAtTheRoundIndex, decoyAtTheSigningEpochsOwnLabel),
        "the three epoch labels must key three DIFFERENT BLS keys for this regression to mean"
            + " anything");

    LedgerState ledger = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, signingEpoch);
    LedgerStateTracker tracker = new LedgerStateTracker(ledger);

    try (ImmutableDb db = new ImmutableDb(tempDir.resolve("immutable"))) {
      db.append(0L, 1L, filled(32, 1), filled(90, 2), filled(10, 3));
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(
              tracker, db, 764_824_073L /* mainnet */, () -> Era.CONWAY, Optional::empty);

      // Sole signer, full stake — the epoch's registered set contains ONLY the key bean actually
      // registered for this round (label C-1), never either decoy.
      List<MithrilAvk.Party> signerSet = List.of(new MithrilAvk.Party(keyInForce, 1_000L));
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
                      "0102030405060708090a0b0c0d0e0f101112131415161718",
                      "{\"k\":1,\"m\":8,\"phi_f\":0.99}"));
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
          "the signer must load its key under the label it REGISTERED it as (C-1) — not C"
              + " (pre-2026-08-30) and not C-2, the round index (2026-08-30..2026-09-22); either of"
              + " those finds a real but WRONG key and reports NOT_ELIGIBLE every single tick");
    }
  }
}
