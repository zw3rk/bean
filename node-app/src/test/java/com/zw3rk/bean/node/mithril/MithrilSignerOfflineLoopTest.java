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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.Bls12381;
import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The <b>offline closed-loop acceptance gate</b> for the S4 Mithril signer (design phase S4, {@code
 * lode/plan/bean-native-mithril.md} §S4, §6.1 "synthesize the gate offline first"). It drives the
 * <em>whole</em> in-JVM pipeline — the {@link BeanMithrilChainObserver} beacon + σ stake (S3), the
 * S2 {@code CardanoDatabaseMerkleRoot} fold, the {@link ProtocolMessage}, the KES-signed
 * registration payload, and the STM single signature — through {@link MithrilSignerLoop} against a
 * <b>recorded/mock aggregator</b>, and asserts, with <b>no network and no external oracle</b>:
 *
 * <ol>
 *   <li>the registration payload verifies — the {@code Sum6Kes} signature over the 192-byte {@code
 *       vk‖pop} checks out under the opcert's hot KES key at the right evolution, the proof of
 *       possession's signature component is valid under the BLS vk, and the opcert's cold signature
 *       authorizes the KES key;
 *   <li>the single signature verifies via bean's <b>own</b> {@link MithrilBls#verify} at the exact
 *       {@code signed_message ‖ avk_root} preimage the aggregator would use, at the correct {@code
 *       signer_index};
 *   <li>the won lottery indexes match bean's <b>own</b> S1 {@link Lottery} eligibility for this
 *       signer's σ stake and the AVK's total stake.
 * </ol>
 *
 * <p>The live {@code release-preprod} register→warm-up→sign→accept run is the residual operator
 * step (it needs network + a funded preprod pool); how to run it is documented in the plan (§S4
 * gate).
 */
final class MithrilSignerOfflineLoopTest {

  @TempDir java.nio.file.Path tempDir;

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** Deterministic per-epoch IKM so the whole gate is reproducible run-to-run. */
  private static LongFunction<byte[]> deterministicIkm(int salt) {
    return epoch -> {
      byte[] ikm = new byte[32];
      for (int i = 0; i < 32; i++) {
        ikm[i] = (byte) (epoch * 31 + i * 7 + salt);
      }
      return ikm;
    };
  }

  private static String sha256Hex(String s) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      return HEX.formatHex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  /** A recording mock of the signer-facing aggregator API. */
  private static final class RecordingAggregator implements SignerAggregatorClient {
    final EpochSettings epochSettings;
    final AggregatorFeatures features;
    String registerBody;
    String signaturesBody;

    RecordingAggregator(EpochSettings epochSettings, AggregatorFeatures features) {
      this.epochSettings = epochSettings;
      this.features = features;
    }

    @Override
    public EpochSettings epochSettings() {
      return epochSettings;
    }

    @Override
    public AggregatorFeatures features() {
      return features;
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
      // Never consulted here: this gate drives the loop with a hand-shaped SignerContext (not
      // LiveSignerContext), so registeredSignerSet is supplied directly by the test, not sourced
      // from the aggregator.
      throw new UnsupportedOperationException(
          "the offline closed-loop gate never calls registeredSigners");
    }
  }

  @Test
  void offlineClosedLoopRegistersAndSignsWithSelfConsistentCrypto() {
    long epoch = 500L;
    long kesStartPeriod = 0L;
    long currentKesPeriod = 5L;
    long expectedEvolutions = currentKesPeriod - kesStartPeriod;

    // ---- forge KES key + opcert (the SAME material block production holds) -------------------
    byte[] kesSeed = filled(32, 0x07);
    byte[] hotKesVkey = Sum6Kes.verificationKey(Sum6Kes.genKey(kesSeed));
    byte[] coldSk = filled(32, 0x09);
    byte[] coldVk = Ed25519.derivePublicKey(coldSk);
    OperationalCert opcert = OperationalCert.issue(coldSk, hotKesVkey, 2L, kesStartPeriod);
    String partyId = "pool1beanmithrilofflinegateexamplepartyid00000000";

    MithrilSignerKeyCustody custody =
        new MithrilSignerKeyCustody(
            Sum6Kes.serialize(Sum6Kes.genKey(kesSeed)),
            opcert,
            coldVk,
            partyId,
            deterministicIkm(0x11));

    // ---- observer (S3): bean's pool carries 700 stake in the `set` snapshot for `epoch` --------
    byte[] beanPool = filled(28, 0xBE);
    Credential delegator = Credential.keyHash(filled(28, 0x11));
    byte[] beanVrf = filled(32, 0xCC);
    StakeSnapshot set =
        new StakeSnapshot(
            Map.of(delegator, 700L),
            Map.of(delegator, beanPool),
            Map.of(HEX.formatHex(beanPool), beanVrf));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    LedgerState ledger = new LedgerState();
    ledger.seedSnapshots(empty, set, empty, epoch);
    LedgerStateTracker tracker = new LedgerStateTracker(ledger);

    try (ImmutableDb db = new ImmutableDb(tempDir.resolve("immutable"))) {
      db.append(0L, 216_005L, filled(32, 0x01), filled(90, 0x02), filled(10, 0x03));
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(
              tracker, db, 764_824_073L /* mainnet */, () -> Era.CONWAY, Optional::empty);

      long ownStake = observer.stakeDistribution(epoch).get(HEX.formatHex(beanPool));
      assertEquals(700L, ownStake, "bean's own signing stake is sourced from S3's σ, not invented");

      // ---- the epoch's registered signer set: self (σ stake) + two modeled peers -------------
      // The loop signs with the key it REGISTERED for this epoch's round: signingKeyLabel(epoch) =
      // epoch - 1, the label it POSTed while the aggregator advertised epoch - 2. Derived from
      // production; the oracle for the label is
      // Regression_mithril_signing_uses_retrieval_epoch_key.
      byte[] beanVk =
          custody.verificationKey(
              MithrilSignerLoop.signingKeyLabel(epoch)); // 96-byte Mithril BLS vk
      byte[] peer1Vk = MithrilBls.verificationKey(Bls12381.blstKeygen(filled(32, 0x21)));
      byte[] peer2Vk = MithrilBls.verificationKey(Bls12381.blstKeygen(filled(32, 0x22)));
      List<MithrilAvk.Party> signerSet =
          List.of(
              new MithrilAvk.Party(beanVk, ownStake),
              new MithrilAvk.Party(peer1Vk, 100L),
              new MithrilAvk.Party(peer2Vk, 200L));
      long totalStake = 700L + 100L + 200L;

      // ---- S2 CardanoDatabaseMerkleRoot (the real MMR root fold over per-file digests) --------
      Map<String, String> perFile = new TreeMap<>();
      perFile.put(MithrilImmutableDigester.fileName(1, "chunk"), sha256Hex("chunk-1"));
      perFile.put(MithrilImmutableDigester.fileName(1, "primary"), sha256Hex("primary-1"));
      perFile.put(MithrilImmutableDigester.fileName(1, "secondary"), sha256Hex("secondary-1"));
      String cardanoDatabaseRoot = CardanoDatabaseDigests.rootHexFromDigests(perFile);

      // ---- mock aggregator + context ----------------------------------------------------------
      SignerAggregatorClient.ProtocolParams params =
          new SignerAggregatorClient.ProtocolParams(5, 256, 0.9);
      RecordingAggregator aggregator =
          new RecordingAggregator(
              new SignerAggregatorClient.EpochSettings(epoch, params, List.of(), List.of()),
              new SignerAggregatorClient.AggregatorFeatures(
                  "0.1.61",
                  List.of("CardanoDatabase", "MithrilStakeDistribution"),
                  "Concatenation"));

      String nextAvkHex = "0102030405060708090a0b0c0d0e0f101112131415161718";
      String nextParamsJson = "{\"k\":5,\"m\":256,\"phi_f\":0.9}";
      MithrilSignerLoop.SignerContext context =
          new MithrilSignerLoop.SignerContext() {
            @Override
            public long currentKesPeriod() {
              return currentKesPeriod;
            }

            @Override
            public String cardanoDatabaseMerkleRoot(MithrilBeacon beacon) {
              return cardanoDatabaseRoot;
            }

            @Override
            public List<MithrilAvk.Party> registeredSignerSet(long e) {
              return signerSet;
            }

            @Override
            public Optional<MithrilSignerLoop.SeedParts> openCardanoDatabaseMessage(long e) {
              return Optional.of(new MithrilSignerLoop.SeedParts(nextAvkHex, nextParamsJson));
            }
          };

      MithrilSignerLoop loop =
          new MithrilSignerLoop(
              observer,
              aggregator,
              custody,
              context,
              new MithrilSignerLoop.Config(java.time.Duration.ofSeconds(1), true));

      // ================= drive the loop: register, then sign =================
      assertEquals(MithrilSignerLoop.TickOutcome.REGISTERED, loop.tick(), "first tick registers");
      assertEquals(
          MithrilSignerLoop.TickOutcome.SIGNED,
          loop.tick(),
          "second tick signs the open CardanoDatabase beacon (bean's 0.7 share wins the lottery)");
      assertEquals(
          MithrilSignerLoop.TickOutcome.ALREADY_SIGNED,
          loop.tick(),
          "the same beacon is not re-signed");

      MithrilBeacon beacon = observer.beacon();

      // ================= GATE 1: the registration payload verifies =================
      // The registration epoch is the aggregator-advertised /epoch-settings.epoch PLUS the recording
      // offset (+1), never bean's local ledger epoch — mithril entities/epoch.rs SIGNER_RECORDING_OFFSET.
      long registrationEpoch = epoch + 1;
      Map<?, ?> reg = (Map<?, ?>) DiagnosticsJson.parse(aggregator.registerBody);
      assertEquals(
          registrationEpoch,
          ((Long) reg.get("epoch")).longValue(),
          "registration epoch = /epoch-settings.epoch + recording offset");
      assertEquals(partyId, reg.get("party_id"));
      assertEquals(
          expectedEvolutions,
          ((Long) reg.get("kes_period")).longValue(),
          "kes_period on the wire is the evolution count = currentKesPeriod − opcert.start");

      byte[][] vkPop =
          MithrilSignerWire.verificationKeyFromHex((String) reg.get("verification_key"));
      byte[] vk96 = vkPop[0];
      byte[] pop96 = vkPop[1];
      // The registered key is keyed by the REGISTRATION epoch (so a restart within the round reuses
      // it), which differs from the signing-side key (`beanVk`, keyed by signingKeyLabel(epoch) =
      // epoch - 1 — see SIGNER_SIGNING_OFFSET's javadoc for how the two compose).
      assertArrayEquals(
          custody.verificationKey(registrationEpoch),
          vk96,
          "registered vk is the REGISTRATION epoch's Mithril BLS vk");

      byte[] kesSig =
          MithrilSignerWire.kesSignatureFromHex((String) reg.get("verification_key_signature"));
      byte[] vkPopBytes = MithrilSignerWire.vkPopBytes(vk96, pop96);
      assertTrue(
          Sum6Kes.verify(hotKesVkey, (int) expectedEvolutions, vkPopBytes, kesSig),
          "the KES signature over the 192-byte vk‖pop verifies at the right evolution");

      // Proof-of-possession: its k1 half is a valid BLS signature of b\"PoP\" under the vk.
      byte[] k1 = Arrays.copyOfRange(pop96, 0, 48);
      assertTrue(
          MithrilBls.verify(k1, vk96, "PoP".getBytes(StandardCharsets.US_ASCII)),
          "the proof of possession's signature component is valid under the registered vk");

      // The opcert on the wire is the forge opcert, and its cold signature authorizes the KES key.
      List<?> opc =
          (List<?>) MithrilSignerWire.parseHexJson((String) reg.get("operational_certificate"));
      List<?> opcInner = (List<?>) opc.get(0);
      OperationalCert wireOpcert =
          new OperationalCert(
              toBytes(opcInner.get(0)),
              (Long) opcInner.get(1),
              (Long) opcInner.get(2),
              toBytes(opcInner.get(3)));
      byte[] wireColdVk = toBytes(opc.get(1));
      assertArrayEquals(hotKesVkey, wireOpcert.hotKesVKey(), "opcert authorizes the forge KES key");
      assertTrue(
          wireOpcert.verify(wireColdVk), "the opcert's cold signature authorizes the hot KES key");

      // ================= GATE 2: the single signature verifies at the exact message
      // =================
      Map<?, ?> sigMsg = (Map<?, ?>) DiagnosticsJson.parse(aggregator.signaturesBody);
      Map<?, ?> entityType = (Map<?, ?>) sigMsg.get("entity_type");
      Map<?, ?> cdb = (Map<?, ?>) entityType.get("CardanoDatabase");
      assertEquals(beacon.epoch(), ((Long) cdb.get("epoch")).longValue());
      assertEquals(
          beacon.immutableFileNumber(), ((Long) cdb.get("immutable_file_number")).longValue());

      // Rebuild the exact ProtocolMessage the signer computed and confirm the wire signed_message.
      ProtocolMessage message =
          MithrilSingleSignature.cardanoDatabaseMessage(
              epoch, cardanoDatabaseRoot, nextAvkHex, nextParamsJson);
      assertEquals(
          message.computeHash(),
          sigMsg.get("signed_message"),
          "the wire signed_message is the ProtocolMessage hash bean computed");

      // Decode the STM single-signature and rebuild the msgp = signed_message ‖ avk_root preimage.
      Map<?, ?> single =
          (Map<?, ?>) MithrilSignerWire.parseHexJson((String) sigMsg.get("signature"));
      byte[] sigma = toBytes(single.get("sigma"));
      long signerIndex = (Long) single.get("signer_index");
      List<?> idxJson = (List<?>) single.get("indexes");

      MithrilAvk.Avk avk = MithrilAvk.build(signerSet);
      assertEquals(totalStake, avk.totalStake());
      assertEquals(
          MithrilAvk.signerIndex(avk, beanVk),
          signerIndex,
          "signer_index is bean's leaf position in the (stake,vk)-ordered AVK");

      byte[] signedMessageAscii =
          ((String) sigMsg.get("signed_message")).getBytes(StandardCharsets.US_ASCII);
      byte[] msgp = concat(signedMessageAscii, avk.root());
      assertTrue(
          MithrilBls.verify(sigma, beanVk, msgp),
          "bean's own verify accepts the single signature at the exact ProtocolMessage ‖ avk_root");

      // ================= GATE 3: the won indexes match S1's own lottery =================
      assertFalse(idxJson.isEmpty(), "bean's 0.7 stake share wins at least one lottery index");
      for (Object o : idxJson) {
        long index = (Long) o;
        assertTrue(index >= 0 && index < params.m(), "index within [0, m)");
        assertTrue(
            Lottery.isWon(
                params.phiF(),
                MithrilBls.evaluateDenseMapping(sigma, msgp, index),
                ownStake,
                totalStake),
            "every submitted index passes bean's own S1 Lottery eligibility (index " + index + ")");
      }
      // And the wire's top-level `indexes` equals the single-sig's own won indexes.
      assertEquals(
          idxJson,
          sigMsg.get("indexes"),
          "the body's top-level won-indexes match the inner single-signature indexes");
    }
  }

  @Test
  void offlineLoopReportsLotteryLostForANegligibleStakeSigner() {
    long epoch = 700L;
    byte[] kesSeed = filled(32, 0x33);
    byte[] hotKesVkey = Sum6Kes.verificationKey(Sum6Kes.genKey(kesSeed));
    byte[] coldSk = filled(32, 0x44);
    OperationalCert opcert = OperationalCert.issue(coldSk, hotKesVkey, 1L, 0L);
    MithrilSignerKeyCustody custody =
        new MithrilSignerKeyCustody(
            Sum6Kes.serialize(Sum6Kes.genKey(kesSeed)),
            opcert,
            Ed25519.derivePublicKey(coldSk),
            "pool1negligible",
            deterministicIkm(0x55));

    LedgerState ledger = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, epoch);
    LedgerStateTracker tracker = new LedgerStateTracker(ledger);

    try (ImmutableDb db = new ImmutableDb(tempDir.resolve("imm2"))) {
      db.append(0L, 1L, filled(32, 1), filled(90, 2), filled(10, 3));
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(
              tracker, db, 764_824_073L, () -> Era.CONWAY, Optional::empty);

      // The loop signs with the key it REGISTERED for this epoch's round: signingKeyLabel(epoch) =
      // epoch - 1. Derived from production, never a second oracle for the label.
      byte[] beanVk = custody.verificationKey(MithrilSignerLoop.signingKeyLabel(epoch));
      // bean holds 1 lovelace out of a billion → essentially certain to win nothing, at tiny phi_f.
      List<MithrilAvk.Party> signerSet =
          new ArrayList<>(
              List.of(
                  new MithrilAvk.Party(beanVk, 1L),
                  new MithrilAvk.Party(
                      MithrilBls.verificationKey(Bls12381.blstKeygen(filled(32, 0x66))),
                      1_000_000_000L)));
      SignerAggregatorClient.ProtocolParams params =
          new SignerAggregatorClient.ProtocolParams(1, 8, 1e-9);
      RecordingAggregator aggregator =
          new RecordingAggregator(
              new SignerAggregatorClient.EpochSettings(epoch, params, List.of(), List.of()),
              new SignerAggregatorClient.AggregatorFeatures(
                  "0.1.61", List.of("CardanoDatabase"), "Concatenation"));
      MithrilSignerLoop.SignerContext context =
          new MithrilSignerLoop.SignerContext() {
            @Override
            public long currentKesPeriod() {
              return 3L;
            }

            @Override
            public String cardanoDatabaseMerkleRoot(MithrilBeacon beacon) {
              return sha256Hex("root");
            }

            @Override
            public List<MithrilAvk.Party> registeredSignerSet(long e) {
              return signerSet;
            }

            @Override
            public Optional<MithrilSignerLoop.SeedParts> openCardanoDatabaseMessage(long e) {
              return Optional.of(new MithrilSignerLoop.SeedParts("aa", "{}"));
            }
          };
      MithrilSignerLoop loop =
          new MithrilSignerLoop(
              observer,
              aggregator,
              custody,
              context,
              new MithrilSignerLoop.Config(java.time.Duration.ofSeconds(1), true));

      assertEquals(MithrilSignerLoop.TickOutcome.REGISTERED, loop.tick());
      assertEquals(
          MithrilSignerLoop.TickOutcome.LOTTERY_LOST,
          loop.tick(),
          "a 1-in-a-billion stake share at phi_f=1e-9 wins no index → nothing submitted");
      // No signature body was posted.
      org.junit.jupiter.api.Assertions.assertEquals(null, aggregator.signaturesBody);
    }
  }

  @Test
  void offlineLoopIsNotEligibleWhenOurKeyIsNotInTheEpochSet() {
    long epoch = 800L;
    byte[] kesSeed = filled(32, 0x77);
    byte[] hotKesVkey = Sum6Kes.verificationKey(Sum6Kes.genKey(kesSeed));
    byte[] coldSk = filled(32, 0x78);
    OperationalCert opcert = OperationalCert.issue(coldSk, hotKesVkey, 1L, 0L);
    MithrilSignerKeyCustody custody =
        new MithrilSignerKeyCustody(
            Sum6Kes.serialize(Sum6Kes.genKey(kesSeed)),
            opcert,
            Ed25519.derivePublicKey(coldSk),
            "pool1warmup",
            deterministicIkm(0x79));

    LedgerState ledger = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, epoch);
    LedgerStateTracker tracker = new LedgerStateTracker(ledger);

    try (ImmutableDb db = new ImmutableDb(tempDir.resolve("imm3"))) {
      db.append(0L, 1L, filled(32, 1), filled(90, 2), filled(10, 3));
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(
              tracker, db, 764_824_073L, () -> Era.CONWAY, Optional::empty);

      // The epoch set contains only OTHER signers (our registration has not warmed up yet).
      List<MithrilAvk.Party> othersOnly =
          List.of(
              new MithrilAvk.Party(
                  MithrilBls.verificationKey(Bls12381.blstKeygen(filled(32, 0x7A))), 500L));
      RecordingAggregator aggregator =
          new RecordingAggregator(
              new SignerAggregatorClient.EpochSettings(
                  epoch,
                  new SignerAggregatorClient.ProtocolParams(1, 8, 0.5),
                  List.of(),
                  List.of()),
              new SignerAggregatorClient.AggregatorFeatures(
                  "0.1.61", List.of("CardanoDatabase"), "Concatenation"));
      MithrilSignerLoop.SignerContext context =
          new MithrilSignerLoop.SignerContext() {
            @Override
            public long currentKesPeriod() {
              return 2L;
            }

            @Override
            public String cardanoDatabaseMerkleRoot(MithrilBeacon beacon) {
              return sha256Hex("r");
            }

            @Override
            public List<MithrilAvk.Party> registeredSignerSet(long e) {
              return othersOnly;
            }

            @Override
            public Optional<MithrilSignerLoop.SeedParts> openCardanoDatabaseMessage(long e) {
              return Optional.of(new MithrilSignerLoop.SeedParts("bb", "{}"));
            }
          };
      MithrilSignerLoop loop =
          new MithrilSignerLoop(
              observer,
              aggregator,
              custody,
              context,
              new MithrilSignerLoop.Config(java.time.Duration.ofSeconds(1), true));

      assertEquals(MithrilSignerLoop.TickOutcome.REGISTERED, loop.tick());
      assertEquals(
          MithrilSignerLoop.TickOutcome.NOT_ELIGIBLE,
          loop.tick(),
          "before the 2-epoch warm-up our key is not in the set — no signature is attempted");
    }
  }

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] out = new byte[a.length + b.length];
    System.arraycopy(a, 0, out, 0, a.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }

  private static byte[] toBytes(Object jsonIntArray) {
    List<?> list = (List<?>) jsonIntArray;
    byte[] out = new byte[list.size()];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) (long) (Long) list.get(i);
    }
    return out;
  }
}
