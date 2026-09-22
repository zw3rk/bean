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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.HeaderMonitor;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The <b>fully-wired live path</b> for the Mithril signer — the S4 live residual ({@code
 * lode/plan/bean-native-mithril.md} §6.4/§6.5). Where {@code MithrilSignerOfflineLoopTest} drove
 * the loop with hand-shaped mocks, this drives the loop through the <b>real</b> {@link
 * LiveSignerContext} over a real {@link ImmutableDb} + {@link LedgerStateTracker} σ + the
 * restart-durable {@link MithrilSignerKeyStore}, against a recording aggregator, and asserts:
 *
 * <ol>
 *   <li>the loop registers then signs, and the single signature verifies via bean's own {@link
 *       MithrilBls} at the exact {@code signed_message ‖ avk_root} preimage — over a {@code
 *       CardanoDatabaseMerkleRoot} the {@link LiveSignerContext} folds from bean's real settled
 *       store (S2), for the last <b>sealed</b> chunk (not the open tip chunk);
 *   <li>the two-epoch warm-up survives a restart — a fresh keystore + custody over the same db dir
 *       re-registers the identical BLS key;
 *   <li>an aggregator outage is fail-safe — every tick returns {@link
 *       MithrilSignerLoop.TickOutcome#ERROR}, never a throw, and nothing is submitted;
 *   <li>the σ-equivalence gate refuses to register a pool bean's own σ does not credit.
 * </ol>
 */
final class MithrilSignerLiveWiringTest {

  @TempDir Path tempDir;

  private static final HexFormat HEX = HexFormat.of();
  private static final long MAINNET = 764_824_073L;
  // A synthetic-but-parseable regular block body [6, [h(3), bytes(0)]] (same shape the S2
  // reconstructor test uses), so MithrilImmutableDigester can frame + digest it byte-for-byte.
  private static final byte[] REG_BODY = HexFormat.of().parseHex("8206824301020340");
  private static final String NEXT_AVK_HEX = "0102030405060708090a0b0c0d0e0f101112131415161718";
  private static final String NEXT_PARAMS_JSON = "{\"k\":1,\"m\":8,\"phi_f\":0.9}";

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A recording, optionally-failing mock of the signer-facing aggregator API. */
  private static final class RecordingAggregator implements SignerAggregatorClient {
    EpochSettings epochSettings;
    AggregatorFeatures features;
    ProtocolMessage certMessage;
    boolean fail;
    String registerBody;
    String signaturesBody;
    // The last submitted body per entity type (so a test can assert MSD signed while
    // CardanoDatabase
    // did not, in the same run) — keyed by the entity_type tag in the /register-signatures body.
    String cardanoDatabaseSignatureBody;
    String mithrilStakeDistributionSignatureBody;

    @Override
    public EpochSettings epochSettings() throws IOException {
      if (fail) {
        throw new IOException("aggregator down");
      }
      return epochSettings;
    }

    @Override
    public AggregatorFeatures features() throws IOException {
      if (fail) {
        throw new IOException("aggregator down");
      }
      return features;
    }

    @Override
    public void registerSigner(String jsonBody) throws IOException {
      if (fail) {
        throw new IOException("aggregator down");
      }
      this.registerBody = jsonBody;
    }

    @Override
    public SignatureOutcome registerSignatures(String jsonBody) throws IOException {
      if (fail) {
        throw new IOException("aggregator down");
      }
      this.signaturesBody = jsonBody;
      Map<?, ?> entity =
          (Map<?, ?>) ((Map<?, ?>) DiagnosticsJson.parse(jsonBody)).get("entity_type");
      if (entity.containsKey("CardanoDatabase")) {
        this.cardanoDatabaseSignatureBody = jsonBody;
      }
      if (entity.containsKey("MithrilStakeDistribution")) {
        this.mithrilStakeDistributionSignatureBody = jsonBody;
      }
      return SignatureOutcome.ACCEPTED;
    }

    @Override
    public Optional<ProtocolMessage> latestCertificateMessage(long epoch) throws IOException {
      if (fail) {
        throw new IOException("aggregator down");
      }
      return Optional.ofNullable(certMessage);
    }

    // The closed registration round(s) LiveSignerContext.registeredSignerSet (the current epoch's
    // stakes) and computeSeedParts (the NEXT epoch's, for the seed-parts fallback) retrieve, keyed
    // by registeredAt (aggregatorFor populates the current-epoch entry; a registration-only test
    // never reaches the call that consults either).
    Map<Long, RegistrationRound> registeredRounds = new java.util.HashMap<>();

    void putRegisteredRound(RegistrationRound round) {
      registeredRounds.put(round.registeredAt(), round);
    }

    @Override
    public RegistrationRound registeredSigners(long epoch) throws IOException {
      if (fail) {
        throw new IOException("aggregator down");
      }
      RegistrationRound round = registeredRounds.get(epoch);
      if (round == null) {
        throw new IOException("no registered round recorded for epoch " + epoch);
      }
      return round;
    }
  }

  /** A pool's forge material (the same block-production keys the signer reuses). */
  private record Pool(
      byte[] kesSeed,
      byte[] coldSk,
      byte[] coldVk,
      OperationalCert opcert,
      byte[] poolId,
      String partyId) {}

  private static Pool pool(int kesSeedByte, int coldSeedByte) {
    byte[] kesSeed = filled(32, kesSeedByte);
    byte[] hotKesVkey = Sum6Kes.verificationKey(Sum6Kes.genKey(kesSeed));
    byte[] coldSk = filled(32, coldSeedByte);
    byte[] coldVk = Ed25519.derivePublicKey(coldSk);
    OperationalCert opcert = OperationalCert.issue(coldSk, hotKesVkey, 3L, 0L);
    byte[] poolId = Blake2b.hash224(coldVk);
    String partyId = PoolIdBech32.toBech32(HEX.formatHex(poolId));
    return new Pool(kesSeed, coldSk, coldVk, opcert, poolId, partyId);
  }

  private static MithrilSignerKeyCustody custody(Pool pool, MithrilSignerKeyStore keyStore) {
    return MithrilSignerKeyCustody.forForgeKeys(
        Sum6Kes.genKey(pool.kesSeed()), pool.opcert(), pool.coldVk(), pool.partyId(), keyStore);
  }

  /** A store with one block in each of chunks 0, 1, 2 (mainnet 21600), tip in chunk 2. */
  private static void seedThreeChunks(ImmutableDb db) {
    db.append(0L, 100L, filled(32, 0x01), filled(20, 0x0a), REG_BODY.clone()); // chunk 0
    db.append(1L, 21_700L, filled(32, 0x02), filled(20, 0x0b), REG_BODY.clone()); // chunk 1
    db.append(2L, 43_300L, filled(32, 0x03), filled(20, 0x0c), REG_BODY.clone()); // chunk 2 (tip)
  }

  /**
   * A <b>snapshot-bootstrapped</b> store: its first block number is nonzero (block 1000), so {@link
   * ImmutableDb#holdsGenesis()} is false and a {@code CardanoDatabase} digest from chunk 0 fails —
   * exactly the mainnet producer's situation (bootstrapped from a Conway Mithril snapshot, it
   * holds no chunk 0). Blocks land in chunks 5, 6, 7 (mainnet 21600), tip in chunk 7.
   */
  private static void seedSnapshotChunks(ImmutableDb db) {
    db.append(1000L, 5L * 21_600L + 10, filled(32, 0x51), filled(20, 0x5a), REG_BODY.clone());
    db.append(1001L, 6L * 21_600L + 10, filled(32, 0x52), filled(20, 0x5b), REG_BODY.clone());
    db.append(1002L, 7L * 21_600L + 10, filled(32, 0x53), filled(20, 0x5c), REG_BODY.clone());
  }

  private static LedgerStateTracker trackerCrediting(byte[] poolId, long stake, long epoch) {
    Credential delegator = Credential.keyHash(filled(28, 0x11));
    StakeSnapshot set =
        new StakeSnapshot(
            Map.of(delegator, stake),
            Map.of(delegator, poolId),
            Map.of(HEX.formatHex(poolId), filled(32, 0xCC)));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    LedgerState ledger = new LedgerState();
    ledger.seedSnapshots(empty, set, empty, epoch);
    return new LedgerStateTracker(ledger);
  }

  /**
   * @param stake the stake the recorded round attributes to {@code pool} — only consulted by tests
   *     that reach signing (registration-only tests never touch {@link
   *     RecordingAggregator#registeredRounds}, so any value is safe there).
   */
  private static RecordingAggregator aggregatorFor(
      Pool pool, MithrilSignerKeyCustody custody, long epoch, long stake) {
    // TWO different epochs, one apart — fusing them into a single variable is precisely the
    // defect this helper used to encode. The ROUND in force at signing epoch `epoch` is
    // registeredDuring(epoch) = epoch - 2: the /signers/registered index LiveSignerContext fetches
    // and asserts signs at `epoch` (registeredRound below). bean's own KEY for that round is
    // stored under signingKeyLabel(epoch) = epoch - 1, the label it POSTed while the aggregator
    // was advertising epoch - 2 (current_signers here).
    long keyLabel = MithrilSignerLoop.signingKeyLabel(epoch);
    long registeredDuring = MithrilSignerLoop.registeredDuring(epoch);
    byte[] vk = custody.verificationKey(keyLabel);
    byte[] pop = MithrilBls.proofOfPossession(custody.blsSecretKey(keyLabel));
    RecordingAggregator agg = new RecordingAggregator();
    agg.epochSettings =
        new SignerAggregatorClient.EpochSettings(
            epoch,
            new SignerAggregatorClient.ProtocolParams(1, 8, 0.9),
            List.of(
                new SignerAggregatorClient.SignerEntry(
                    pool.partyId(), MithrilSignerWire.verificationKeyHex(vk, pop))),
            List.of());
    agg.features =
        new SignerAggregatorClient.AggregatorFeatures(
            "0.1.61", List.of("CardanoDatabase"), "Concatenation");
    EnumMap<ProtocolMessage.PartKey, String> seedParts =
        new EnumMap<>(ProtocolMessage.PartKey.class);
    seedParts.put(ProtocolMessage.PartKey.NEXT_AGGREGATE_VERIFICATION_KEY, NEXT_AVK_HEX);
    seedParts.put(ProtocolMessage.PartKey.NEXT_PROTOCOL_PARAMETERS, NEXT_PARAMS_JSON);
    agg.certMessage = new ProtocolMessage(seedParts);
    agg.putRegisteredRound(
        new SignerAggregatorClient.RegistrationRound(
            registeredDuring,
            epoch,
            List.of(new SignerAggregatorClient.Registration(pool.partyId(), stake))));
    return agg;
  }

  /** As {@link #aggregatorFor} but advertising an explicit set of signed-entity types. */
  private static RecordingAggregator aggregatorAdvertising(
      Pool pool, MithrilSignerKeyCustody custody, long epoch, long stake, List<String> entityTypes) {
    RecordingAggregator agg = aggregatorFor(pool, custody, epoch, stake);
    agg.features =
        new SignerAggregatorClient.AggregatorFeatures("0.1.61", entityTypes, "Concatenation");
    return agg;
  }

  private LiveSignerContext liveContext(
      BeanMithrilChainObserver observer,
      RecordingAggregator agg,
      ImmutableDb db,
      Pool pool,
      long kesSlot) {
    return new LiveSignerContext(
        observer,
        agg,
        db,
        ImmutableChunkInfo.forNetwork("mainnet"),
        (LongSupplier) () -> kesSlot,
        HEX.formatHex(pool.poolId()));
  }

  @Test
  void fullyWiredLoopRegistersThenSignsAndTheCryptoVerifies() {
    long epoch = 500L;
    long kesSlot = 3L * HeaderMonitor.SLOTS_PER_KES_PERIOD; // KES period 3, evolutions 3
    Pool pool = pool(0x07, 0x09);

    try (ImmutableDb db = new ImmutableDb(tempDir.resolve("imm"))) {
      seedThreeChunks(db);
      LedgerStateTracker tracker = trackerCrediting(pool.poolId(), 700L, epoch);
      MithrilSignerKeyStore keyStore = new MithrilSignerKeyStore(tempDir.resolve("keys"));
      MithrilSignerKeyCustody custody = custody(pool, keyStore);
      RecordingAggregator agg = aggregatorFor(pool, custody, epoch, 700L);
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(tracker, db, MAINNET, () -> Era.CONWAY, Optional::empty);
      LiveSignerContext context = liveContext(observer, agg, db, pool, kesSlot);

      MithrilSignerLoop loop =
          new MithrilSignerLoop(
              observer,
              agg,
              custody,
              context,
              new MithrilSignerLoop.Config(Duration.ofSeconds(1), true));

      assertEquals(MithrilSignerLoop.TickOutcome.REGISTERED, loop.tick(), "first tick registers");
      assertEquals(
          MithrilSignerLoop.TickOutcome.SIGNED,
          loop.tick(),
          "second tick signs the last sealed CardanoDatabase chunk (bean is the sole, full-stake"
              + " signer ⇒ wins the lottery)");
      assertEquals(MithrilSignerLoop.TickOutcome.ALREADY_SIGNED, loop.tick());

      // ---- The signed beacon is the last SEALED chunk (1), not the open tip chunk (2). ----
      MithrilBeacon observed = observer.beacon();
      assertEquals(2L, observed.immutableFileNumber(), "the observed beacon is the tip chunk");
      MithrilBeacon signed = context.signableBeacon(observed);
      assertEquals(1L, signed.immutableFileNumber(), "bean signs the last fully-sealed chunk");

      // ---- The merkle root came from bean's real store via the LiveSignerContext (S2 wiring).
      // ----
      String rootFromContext = context.cardanoDatabaseMerkleRoot(signed);
      String rootFromDigester =
          new MithrilImmutableDigester(ImmutableChunkInfo.forNetwork("mainnet"))
              .digest(db, 0, 1)
              .rootHex();
      assertEquals(
          rootFromDigester,
          rootFromContext,
          "the context folds the real settled store (byte-exact)");

      // ---- Registration payload verifies (KES over vk‖pop, PoP, opcert). ----
      Map<?, ?> reg = (Map<?, ?>) DiagnosticsJson.parse(agg.registerBody);
      assertEquals(pool.partyId(), reg.get("party_id"));
      assertEquals(3L, ((Long) reg.get("kes_period")).longValue(), "evolutions = period − start");
      byte[][] vkPop =
          MithrilSignerWire.verificationKeyFromHex((String) reg.get("verification_key"));
      byte[] kesSig =
          MithrilSignerWire.kesSignatureFromHex((String) reg.get("verification_key_signature"));
      byte[] hotKesVkey = Sum6Kes.verificationKey(Sum6Kes.genKey(pool.kesSeed()));
      assertTrue(
          Sum6Kes.verify(hotKesVkey, 3, MithrilSignerWire.vkPopBytes(vkPop[0], vkPop[1]), kesSig),
          "the KES signature over the 192-byte vk‖pop verifies at evolution 3");
      byte[] k1 = Arrays.copyOfRange(vkPop[1], 0, 48);
      assertTrue(
          MithrilBls.verify(k1, vkPop[0], "PoP".getBytes(StandardCharsets.US_ASCII)),
          "the proof of possession's signature component is valid under the registered vk");

      // ---- The single signature verifies via bean's own crypto at the exact preimage. ----
      Map<?, ?> sigMsg = (Map<?, ?>) DiagnosticsJson.parse(agg.signaturesBody);
      Map<?, ?> cdb = (Map<?, ?>) ((Map<?, ?>) sigMsg.get("entity_type")).get("CardanoDatabase");
      assertEquals(
          1L, ((Long) cdb.get("immutable_file_number")).longValue(), "signed the sealed chunk");

      // The loop signed with the key it registered for this epoch's round: signingKeyLabel(epoch).
      byte[] beanVk = custody.verificationKey(MithrilSignerLoop.signingKeyLabel(epoch));
      ProtocolMessage message =
          MithrilSingleSignature.cardanoDatabaseMessage(
              epoch, rootFromContext, NEXT_AVK_HEX, NEXT_PARAMS_JSON);
      assertEquals(
          message.computeHash(), sigMsg.get("signed_message"), "wire signed_message is bean's");

      MithrilAvk.Avk avk = MithrilAvk.build(List.of(new MithrilAvk.Party(beanVk, 700L)));
      byte[] msgp = concat(message.computeHash().getBytes(StandardCharsets.US_ASCII), avk.root());
      Map<?, ?> single =
          (Map<?, ?>) MithrilSignerWire.parseHexJson((String) sigMsg.get("signature"));
      byte[] sigma = toBytes(single.get("sigma"));
      assertTrue(
          MithrilBls.verify(sigma, beanVk, msgp),
          "bean's own verify accepts the single signature at signed_message ‖ avk_root");
    }
  }

  @Test
  void registerUsesAggregatorAdvertisedEpochNotLocalLedgerEpoch() {
    // Reproduces the first live mainnet register failure (2026-07-20). The network was at epoch 644,
    // so the aggregator's /epoch-settings advertised 644 and opened its registration round for 645
    // (the recording offset, +1). bean's own ledger fold lagged a epoch behind (643). The OLD loop
    // registered for bean's LOCAL epoch (643); the aggregator rejected it with HTTP 500
    // "unexpected signer registration round epoch: current_round_epoch: 645, received_epoch: 643".
    // The loop must register for the aggregator-advertised epoch + recording offset = 645, sourced
    // from /epoch-settings — never bean's local ledger. (mithril entities/epoch.rs @ e5f3c86b:
    // SIGNER_RECORDING_OFFSET = 1; mithril-signer runtime/runner.rs register_signer_to_aggregator
    // POSTs epoch_of_current_data().offset_to_recording_epoch().)
    long localLedgerEpoch = 643L; // bean's lagging ledger fold — what the OLD loop wrongly sent
    long aggregatorEpoch = 644L; // /epoch-settings.epoch (the network's current epoch)
    long expectedRegistrationEpoch = 645L; // aggregatorEpoch + SIGNER_RECORDING_OFFSET
    Pool pool = pool(0x41, 0x43);

    try (ImmutableDb db = new ImmutableDb(tempDir.resolve("imm"))) {
      seedThreeChunks(db);
      // σ credits our pool for bean's local epoch (643) — the σ gate answers the local epoch.
      LedgerStateTracker tracker = trackerCrediting(pool.poolId(), 700L, localLedgerEpoch);
      MithrilSignerKeyCustody custody =
          custody(pool, new MithrilSignerKeyStore(tempDir.resolve("k")));
      // The aggregator advertises its CURRENT epoch (644); bean's observer is a epoch behind (643).
      // This test only exercises registration, never signing, so the recorded stake is unconsulted.
      RecordingAggregator agg = aggregatorFor(pool, custody, aggregatorEpoch, 700L);
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(tracker, db, MAINNET, () -> Era.CONWAY, Optional::empty);
      LiveSignerContext context =
          liveContext(observer, agg, db, pool, 3L * HeaderMonitor.SLOTS_PER_KES_PERIOD);
      MithrilSignerLoop loop =
          new MithrilSignerLoop(
              observer,
              agg,
              custody,
              context,
              new MithrilSignerLoop.Config(Duration.ofSeconds(1), true));

      assertEquals(
          MithrilSignerLoop.TickOutcome.REGISTERED, loop.tick(), "the σ gate lets it register");

      Map<?, ?> reg = (Map<?, ?>) DiagnosticsJson.parse(agg.registerBody);
      assertEquals(
          expectedRegistrationEpoch,
          ((Long) reg.get("epoch")).longValue(),
          "registers for /epoch-settings.epoch(644) + recording offset = 645, NOT bean's local"
              + " 643");

      // The registered BLS key is keyed by the registration epoch, so the wire vk is vk[645] — the
      // key a restart within the round (and the signature 2 epochs later) must reuse.
      byte[][] vkPop =
          MithrilSignerWire.verificationKeyFromHex((String) reg.get("verification_key"));
      assertArrayEquals(
          custody.verificationKey(expectedRegistrationEpoch),
          vkPop[0],
          "the registered key is keyed on the registration epoch (645)");
    }
  }

  @Test
  void warmupKeySurvivesARestart() {
    long epoch = 620L;
    long kesSlot = 2L * HeaderMonitor.SLOTS_PER_KES_PERIOD;
    Pool pool = pool(0x21, 0x22);
    Path keysDir = tempDir.resolve("keys");

    try (ImmutableDb db = new ImmutableDb(tempDir.resolve("imm"))) {
      seedThreeChunks(db);
      LedgerStateTracker tracker = trackerCrediting(pool.poolId(), 500L, epoch);

      // --- process 1: register ---
      MithrilSignerKeyCustody custody1 = custody(pool, new MithrilSignerKeyStore(keysDir));
      RecordingAggregator agg1 = aggregatorFor(pool, custody1, epoch, 500L);
      BeanMithrilChainObserver observer1 =
          new BeanMithrilChainObserver(tracker, db, MAINNET, () -> Era.CONWAY, Optional::empty);
      MithrilSignerLoop loop1 =
          new MithrilSignerLoop(
              observer1,
              agg1,
              custody1,
              liveContext(observer1, agg1, db, pool, kesSlot),
              new MithrilSignerLoop.Config(Duration.ofSeconds(1), true));
      assertEquals(MithrilSignerLoop.TickOutcome.REGISTERED, loop1.tick());
      String vkHex1 =
          (String) ((Map<?, ?>) DiagnosticsJson.parse(agg1.registerBody)).get("verification_key");

      // --- process 2: a fresh keystore + custody over the SAME dir (a restart) ---
      MithrilSignerKeyCustody custody2 = custody(pool, new MithrilSignerKeyStore(keysDir));
      RecordingAggregator agg2 = aggregatorFor(pool, custody2, epoch, 500L);
      BeanMithrilChainObserver observer2 =
          new BeanMithrilChainObserver(tracker, db, MAINNET, () -> Era.CONWAY, Optional::empty);
      MithrilSignerLoop loop2 =
          new MithrilSignerLoop(
              observer2,
              agg2,
              custody2,
              liveContext(observer2, agg2, db, pool, kesSlot),
              new MithrilSignerLoop.Config(Duration.ofSeconds(1), true));
      assertEquals(MithrilSignerLoop.TickOutcome.REGISTERED, loop2.tick());
      String vkHex2 =
          (String) ((Map<?, ?>) DiagnosticsJson.parse(agg2.registerBody)).get("verification_key");

      assertEquals(
          vkHex1,
          vkHex2,
          "after a restart the signer re-registers the IDENTICAL BLS key (warm-up continuity)");
      // The durable key is keyed on the REGISTRATION epoch (advertised epoch + recording offset),
      // so the restarted custody must reproduce the same key for THAT epoch, not a fresh random one.
      long registrationEpoch = epoch + 1;
      assertArrayEquals(
          custody1.verificationKey(registrationEpoch),
          custody2.verificationKey(registrationEpoch),
          "the durable keystore, not a fresh random key, drives the restarted custody");
    }
  }

  @Test
  void aggregatorOutageIsFailSafeAndSubmitsNothing() {
    long epoch = 700L;
    Pool pool = pool(0x33, 0x34);
    try (ImmutableDb db = new ImmutableDb(tempDir.resolve("imm"))) {
      seedThreeChunks(db);
      LedgerStateTracker tracker = trackerCrediting(pool.poolId(), 500L, epoch);
      MithrilSignerKeyCustody custody =
          custody(pool, new MithrilSignerKeyStore(tempDir.resolve("k")));
      RecordingAggregator agg = aggregatorFor(pool, custody, epoch, 500L);
      agg.fail = true; // the aggregator is unreachable
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(tracker, db, MAINNET, () -> Era.CONWAY, Optional::empty);
      MithrilSignerLoop loop =
          new MithrilSignerLoop(
              observer,
              agg,
              custody,
              liveContext(observer, agg, db, pool, 3L * HeaderMonitor.SLOTS_PER_KES_PERIOD),
              new MithrilSignerLoop.Config(Duration.ofSeconds(1), true));

      // Every tick is caught inside the loop — a throw would escape here and fail the test.
      assertEquals(MithrilSignerLoop.TickOutcome.ERROR, loop.tick(), "a down aggregator ⇒ ERROR");
      assertEquals(
          MithrilSignerLoop.TickOutcome.ERROR, loop.tick(), "…and it retries, never fatal");
      assertNull(agg.registerBody, "nothing was registered");
      assertNull(agg.signaturesBody, "nothing was signed");
    }
  }

  @Test
  void sigmaGateBlocksRegistrationWhenTheNetworkDoesNotCreditThePool() {
    long epoch = 800L;
    Pool pool = pool(0x55, 0x56);
    try (ImmutableDb db = new ImmutableDb(tempDir.resolve("imm"))) {
      seedThreeChunks(db);
      // σ credits a DIFFERENT pool, not ours — the gate must refuse.
      LedgerStateTracker tracker = trackerCrediting(filled(28, 0xEE), 1_000L, epoch);
      MithrilSignerKeyCustody custody =
          custody(pool, new MithrilSignerKeyStore(tempDir.resolve("k")));
      // Registration is blocked by the σ gate before signing is ever reached — the recorded round's
      // stake is unconsulted; bean has no σ for this pool either way.
      RecordingAggregator agg = aggregatorFor(pool, custody, epoch, 0L);
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(tracker, db, MAINNET, () -> Era.CONWAY, Optional::empty);
      LiveSignerContext context =
          liveContext(observer, agg, db, pool, 3L * HeaderMonitor.SLOTS_PER_KES_PERIOD);

      assertTrue(
          context.registrationRejectionReason(epoch).isPresent(),
          "the σ gate returns a reason when the pool has no stake");

      MithrilSignerLoop loop =
          new MithrilSignerLoop(
              observer,
              agg,
              custody,
              context,
              new MithrilSignerLoop.Config(Duration.ofSeconds(1), true));
      assertEquals(
          MithrilSignerLoop.TickOutcome.REGISTRATION_BLOCKED,
          loop.tick(),
          "a pool with no σ is fail-closed — never registered");
      assertNull(agg.registerBody, "the wrong-σ key was never submitted");
    }
  }

  @Test
  void mithrilStakeDistributionRegisterThenSignsAndTheCryptoVerifies() {
    long epoch = 550L;
    long kesSlot = 3L * HeaderMonitor.SLOTS_PER_KES_PERIOD;
    Pool pool = pool(0x17, 0x19);

    try (ImmutableDb db = new ImmutableDb(tempDir.resolve("imm"))) {
      seedThreeChunks(db);
      LedgerStateTracker tracker = trackerCrediting(pool.poolId(), 700L, epoch);
      MithrilSignerKeyCustody custody =
          custody(pool, new MithrilSignerKeyStore(tempDir.resolve("k")));
      // Advertise ONLY MithrilStakeDistribution — the snapshot-friendly entity in isolation.
      RecordingAggregator agg =
          aggregatorAdvertising(pool, custody, epoch, 700L, List.of("MithrilStakeDistribution"));
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(tracker, db, MAINNET, () -> Era.CONWAY, Optional::empty);
      LiveSignerContext context = liveContext(observer, agg, db, pool, kesSlot);
      MithrilSignerLoop loop =
          new MithrilSignerLoop(
              observer,
              agg,
              custody,
              context,
              new MithrilSignerLoop.Config(Duration.ofSeconds(1), true));

      assertEquals(MithrilSignerLoop.TickOutcome.REGISTERED, loop.tick(), "first tick registers");
      assertEquals(
          MithrilSignerLoop.TickOutcome.SIGNED,
          loop.tick(),
          "MithrilStakeDistribution signs — σ gives the AVK; no immutable digest is touched");
      assertEquals(
          MithrilSignerLoop.TickOutcome.ALREADY_SIGNED,
          loop.tick(),
          "the epoch's MSD isn't re-signed");

      assertNull(
          agg.cardanoDatabaseSignatureBody, "CardanoDatabase was not advertised, so not signed");
      assertNotNull(agg.mithrilStakeDistributionSignatureBody, "the MSD signature was submitted");

      // ---- The MSD register-signatures body is byte-correct + verifies via bean's own crypto.
      // ----
      Map<?, ?> sigMsg = (Map<?, ?>) DiagnosticsJson.parse(agg.mithrilStakeDistributionSignatureBody);
      assertEquals(
          epoch,
          ((Long) ((Map<?, ?>) sigMsg.get("entity_type")).get("MithrilStakeDistribution"))
              .longValue(),
          "the MSD entity_type carries the epoch as a bare integer");

      // The loop signed with the key it registered for this epoch's round: signingKeyLabel(epoch).
      byte[] beanVk = custody.verificationKey(MithrilSignerLoop.signingKeyLabel(epoch));
      ProtocolMessage message =
          MithrilSingleSignature.mithrilStakeDistributionMessage(
              epoch, NEXT_AVK_HEX, NEXT_PARAMS_JSON);
      assertEquals(
          message.computeHash(),
          sigMsg.get("signed_message"),
          "wire signed_message is the MSD ProtocolMessage hash (seed parts only, no merkle root)");

      MithrilAvk.Avk avk = MithrilAvk.build(List.of(new MithrilAvk.Party(beanVk, 700L)));
      byte[] msgp = concat(message.computeHash().getBytes(StandardCharsets.US_ASCII), avk.root());
      Map<?, ?> single =
          (Map<?, ?>) MithrilSignerWire.parseHexJson((String) sigMsg.get("signature"));
      byte[] sigma = toBytes(single.get("sigma"));
      assertTrue(
          MithrilBls.verify(sigma, beanVk, msgp),
          "bean's own verify accepts the MSD single signature at signed_message ‖ avk_root");
    }
  }

  @Test
  void snapshotBootstrappedNodeSignsMithrilStakeDistributionWhileCardanoDatabaseFailsSafe() {
    long epoch = 640L;
    long kesSlot = 3L * HeaderMonitor.SLOTS_PER_KES_PERIOD;
    Pool pool = pool(0x2b, 0x2d);

    try (ImmutableDb db = new ImmutableDb(tempDir.resolve("imm"))) {
      seedSnapshotChunks(db); // NO genesis — a CardanoDatabase root cannot be folded from chunk 0
      LedgerStateTracker tracker = trackerCrediting(pool.poolId(), 700L, epoch);
      MithrilSignerKeyCustody custody =
          custody(pool, new MithrilSignerKeyStore(tempDir.resolve("k")));
      // The aggregator advertises BOTH entities — the node itself decides what it can sign.
      RecordingAggregator agg =
          aggregatorAdvertising(
              pool, custody, epoch, 700L, List.of("MithrilStakeDistribution", "CardanoDatabase"));
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(tracker, db, MAINNET, () -> Era.CONWAY, Optional::empty);
      LiveSignerContext context = liveContext(observer, agg, db, pool, kesSlot);
      MithrilSignerLoop loop =
          new MithrilSignerLoop(
              observer,
              agg,
              custody,
              context,
              new MithrilSignerLoop.Config(Duration.ofSeconds(1), true));

      // The CardanoDatabase digest genuinely fails on this snapshot store (the real fail-safe
      // cause).
      MithrilBeacon sealed = context.signableBeacon(observer.beacon());
      assertThrows(
          RuntimeException.class,
          () -> context.cardanoDatabaseMerkleRoot(sealed),
          "a snapshot-bootstrapped store cannot fold a CardanoDatabase root from genesis");

      assertEquals(MithrilSignerLoop.TickOutcome.REGISTERED, loop.tick());
      // tick 2: MSD signs (no digest); CardanoDatabase is attempted but its digest throws →
      // isolated.
      assertEquals(
          MithrilSignerLoop.TickOutcome.SIGNED,
          loop.tick(),
          "the snapshot node signs MithrilStakeDistribution (it has σ, needs no from-genesis db)");
      assertNotNull(agg.mithrilStakeDistributionSignatureBody, "MSD signature submitted");
      assertNull(
          agg.cardanoDatabaseSignatureBody, "CardanoDatabase never submitted — it fails safe");

      // tick 3: MSD already signed; CardanoDatabase still unavailable → a graceful skip, NOT an
      // ERROR.
      assertEquals(
          MithrilSignerLoop.TickOutcome.CARDANO_DATABASE_UNAVAILABLE,
          loop.tick(),
          "CardanoDatabase degrades to a distinct skip on a snapshot node, never a hard error");
      assertNull(agg.cardanoDatabaseSignatureBody);

      // The snapshot node's MSD signature still verifies at the exact preimage.
      Map<?, ?> sigMsg = (Map<?, ?>) DiagnosticsJson.parse(agg.mithrilStakeDistributionSignatureBody);
      // The loop signed with the key it registered for this epoch's round: signingKeyLabel(epoch).
      byte[] beanVk = custody.verificationKey(MithrilSignerLoop.signingKeyLabel(epoch));
      ProtocolMessage message =
          MithrilSingleSignature.mithrilStakeDistributionMessage(
              epoch, NEXT_AVK_HEX, NEXT_PARAMS_JSON);
      MithrilAvk.Avk avk = MithrilAvk.build(List.of(new MithrilAvk.Party(beanVk, 700L)));
      byte[] msgp = concat(message.computeHash().getBytes(StandardCharsets.US_ASCII), avk.root());
      byte[] sigma =
          toBytes(
              ((Map<?, ?>) MithrilSignerWire.parseHexJson((String) sigMsg.get("signature")))
                  .get("sigma"));
      assertTrue(
          MithrilBls.verify(sigma, beanVk, msgp),
          "the snapshot node's MSD single signature verifies");
    }
  }

  @Test
  void sigmaGateBlocksMithrilStakeDistributionRegistrationWhenThePoolHasNoStake() {
    long epoch = 900L;
    Pool pool = pool(0x61, 0x62);
    try (ImmutableDb db = new ImmutableDb(tempDir.resolve("imm"))) {
      seedSnapshotChunks(db);
      // σ credits a DIFFERENT pool — the shared σ gate must refuse even the snapshot-only MSD path.
      LedgerStateTracker tracker = trackerCrediting(filled(28, 0xEE), 1_000L, epoch);
      MithrilSignerKeyCustody custody =
          custody(pool, new MithrilSignerKeyStore(tempDir.resolve("k")));
      // Registration is blocked by the σ gate before signing is ever reached.
      RecordingAggregator agg =
          aggregatorAdvertising(pool, custody, epoch, 0L, List.of("MithrilStakeDistribution"));
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(tracker, db, MAINNET, () -> Era.CONWAY, Optional::empty);
      LiveSignerContext context =
          liveContext(observer, agg, db, pool, 3L * HeaderMonitor.SLOTS_PER_KES_PERIOD);
      MithrilSignerLoop loop =
          new MithrilSignerLoop(
              observer,
              agg,
              custody,
              context,
              new MithrilSignerLoop.Config(Duration.ofSeconds(1), true));

      assertEquals(
          MithrilSignerLoop.TickOutcome.REGISTRATION_BLOCKED,
          loop.tick(),
          "the σ gate refuses registration even when only MithrilStakeDistribution is targeted");
      assertNull(agg.registerBody, "nothing was registered");
      assertNull(agg.mithrilStakeDistributionSignatureBody, "and nothing was signed");
    }
  }

  @Test
  void computesSeedPartsLocallyWhenNoCertificateExistsYetForTheEpoch() {
    // B3: the epoch's FIRST certificate is not sealed until ~2 minutes after the epoch opens, a
    // window the tick interval almost always misses. When openSeedParts finds no certificate for
    // the signing epoch, LiveSignerContext must compute the seed parts locally instead of skipping
    // the whole epoch's signature.
    long epoch = 1000L;
    long kesSlot = 3L * HeaderMonitor.SLOTS_PER_KES_PERIOD;
    Pool pool = pool(0x71, 0x72);

    try (ImmutableDb db = new ImmutableDb(tempDir.resolve("imm"))) {
      seedThreeChunks(db);
      LedgerStateTracker tracker = trackerCrediting(pool.poolId(), 700L, epoch);
      MithrilSignerKeyCustody custody =
          custody(pool, new MithrilSignerKeyStore(tempDir.resolve("k")));

      // bean's KEY for THIS epoch's own signing: signingKeyLabel(epoch) = 999 (a LABEL, not the
      // round index 998 below).
      long currentLabel = MithrilSignerLoop.signingKeyLabel(epoch);
      byte[] currentVk = custody.verificationKey(currentLabel);
      byte[] currentPop = MithrilBls.proofOfPossession(custody.blsSecretKey(currentLabel));
      // bean's KEY for epoch+1 — what next_signers advertises, and what computeSeedParts joins for
      // the NEXT epoch's AVK part: signingKeyLabel(epoch + 1) = 1000.
      long nextLabel = MithrilSignerLoop.signingKeyLabel(epoch + 1);
      byte[] nextVk = custody.verificationKey(nextLabel);
      byte[] nextPop = MithrilBls.proofOfPossession(custody.blsSecretKey(nextLabel));

      SignerAggregatorClient.ProtocolParams params =
          new SignerAggregatorClient.ProtocolParams(1, 8, 0.9);
      RecordingAggregator agg = new RecordingAggregator();
      agg.epochSettings =
          new SignerAggregatorClient.EpochSettings(
              epoch,
              params,
              List.of(
                  new SignerAggregatorClient.SignerEntry(
                      pool.partyId(), MithrilSignerWire.verificationKeyHex(currentVk, currentPop))),
              List.of(
                  new SignerAggregatorClient.SignerEntry(
                      pool.partyId(), MithrilSignerWire.verificationKeyHex(nextVk, nextPop))));
      agg.features =
          new SignerAggregatorClient.AggregatorFeatures(
              "0.1.61", List.of("MithrilStakeDistribution"), "Concatenation");
      agg.certMessage = null; // no certificate sealed yet for this epoch
      // The ROUND in force for THIS epoch's own signing (registeredSignerSet's join) — 998,
      // unchanged: the round index is not the key label.
      agg.putRegisteredRound(
          new SignerAggregatorClient.RegistrationRound(
              MithrilSignerLoop.registeredDuring(epoch),
              epoch,
              List.of(new SignerAggregatorClient.Registration(pool.partyId(), 700L))));
      // The ROUND that will sign epoch+1 (computeSeedParts's join for the NEXT epoch's AVK part).
      agg.putRegisteredRound(
          new SignerAggregatorClient.RegistrationRound(
              MithrilSignerLoop.registeredDuring(epoch + 1),
              epoch + 1,
              List.of(new SignerAggregatorClient.Registration(pool.partyId(), 700L))));

      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(tracker, db, MAINNET, () -> Era.CONWAY, Optional::empty);
      LiveSignerContext context = liveContext(observer, agg, db, pool, kesSlot);
      MithrilSignerLoop loop =
          new MithrilSignerLoop(
              observer,
              agg,
              custody,
              context,
              new MithrilSignerLoop.Config(Duration.ofSeconds(1), true));

      assertEquals(MithrilSignerLoop.TickOutcome.REGISTERED, loop.tick());
      assertEquals(
          MithrilSignerLoop.TickOutcome.SIGNED,
          loop.tick(),
          "no certificate exists yet, so the loop must compute the seed parts locally rather than"
              + " report NO_OPEN_MESSAGE");

      // The signed message's seed parts are exactly what a bystander would independently compute
      // from next_signers (bean's signingKeyLabel(epoch + 1) key) joined with the stakes recorded
      // by the round registeredDuring(epoch + 1) = epoch - 1 (700L).
      List<MithrilAvk.Party> nextParties = List.of(new MithrilAvk.Party(nextVk, 700L));
      String expectedNextAvkHex = MithrilSeedParts.nextAggregateVerificationKeyHex(nextParties);
      String expectedParamsHash =
          MithrilSeedParts.protocolParametersHashHex(params.k(), params.m(), params.phiF());

      ProtocolMessage expectedMessage =
          MithrilSingleSignature.mithrilStakeDistributionMessage(
              epoch, expectedNextAvkHex, expectedParamsHash);
      Map<?, ?> sigMsg = (Map<?, ?>) DiagnosticsJson.parse(agg.mithrilStakeDistributionSignatureBody);
      assertEquals(
          expectedMessage.computeHash(),
          sigMsg.get("signed_message"),
          "the locally-computed seed parts feed the exact same ProtocolMessage a real certificate's"
              + " parts would");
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
