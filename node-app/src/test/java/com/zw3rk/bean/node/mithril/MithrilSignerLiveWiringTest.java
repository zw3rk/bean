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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.HeaderMonitor;
import com.zw3rk.bean.node.LedgerStateTracker;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The <b>fully-wired live path</b> for the Mithril signer — the S4 live residual ({@code
 * lode/plan/bean-native-mithril.md} §6.4/§6.5). Where {@code MithrilSignerOfflineLoopTest} drove the
 * loop with hand-shaped mocks, this drives the loop through the <b>real</b> {@link LiveSignerContext}
 * over a real {@link ImmutableDb} + {@link LedgerStateTracker} σ + the restart-durable {@link
 * MithrilSignerKeyStore}, against a recording aggregator, and asserts:
 *
 * <ol>
 *   <li>the loop registers then signs, and the single signature verifies via bean's own {@link
 *       MithrilBls} at the exact {@code signed_message ‖ avk_root} preimage — over a {@code
 *       CardanoDatabaseMerkleRoot} the {@link LiveSignerContext} folds from bean's real settled store
 *       (S2), for the last <b>sealed</b> chunk (not the open tip chunk);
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
  private static final byte[] REG_BODY =
      HexFormat.of().parseHex("8206824301020340");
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
      return SignatureOutcome.ACCEPTED;
    }

    @Override
    public Optional<ProtocolMessage> latestCertificateMessage(long epoch) throws IOException {
      if (fail) {
        throw new IOException("aggregator down");
      }
      return Optional.ofNullable(certMessage);
    }
  }

  /** A pool's forge material (the same block-production keys the signer reuses). */
  private record Pool(byte[] kesSeed, byte[] coldSk, byte[] coldVk, OperationalCert opcert,
      byte[] poolId, String partyId) {}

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

  private static RecordingAggregator aggregatorFor(Pool pool, MithrilSignerKeyCustody custody,
      long epoch) {
    byte[] vk = custody.verificationKey(epoch);
    byte[] pop = MithrilBls.proofOfPossession(custody.blsSecretKey(epoch));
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
    agg.certMessage =
        ProtocolMessage.of(
            new Object[][] {
              {ProtocolMessage.PartKey.NEXT_AGGREGATE_VERIFICATION_KEY, NEXT_AVK_HEX},
              {ProtocolMessage.PartKey.NEXT_PROTOCOL_PARAMETERS, NEXT_PARAMS_JSON}
            });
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
      RecordingAggregator agg = aggregatorFor(pool, custody, epoch);
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(tracker, db, MAINNET, () -> Era.CONWAY, Optional::empty);
      LiveSignerContext context = liveContext(observer, agg, db, pool, kesSlot);

      MithrilSignerLoop loop =
          new MithrilSignerLoop(
              observer, agg, custody, context, new MithrilSignerLoop.Config(Duration.ofSeconds(1), true));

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

      // ---- The merkle root came from bean's real store via the LiveSignerContext (S2 wiring). ----
      String rootFromContext = context.cardanoDatabaseMerkleRoot(signed);
      String rootFromDigester =
          new MithrilImmutableDigester(ImmutableChunkInfo.forNetwork("mainnet"))
              .digest(db, 0, 1)
              .rootHex();
      assertEquals(
          rootFromDigester, rootFromContext, "the context folds the real settled store (byte-exact)");

      // ---- Registration payload verifies (KES over vk‖pop, PoP, opcert). ----
      Map<?, ?> reg = (Map<?, ?>) MithrilJson.parse(agg.registerBody);
      assertEquals(pool.partyId(), reg.get("party_id"));
      assertEquals(3L, ((Long) reg.get("kes_period")).longValue(), "evolutions = period − start");
      byte[][] vkPop =
          MithrilSignerWire.verificationKeyFromHex((String) reg.get("verification_key"));
      byte[] kesSig =
          MithrilSignerWire.kesSignatureFromHex((String) reg.get("verification_key_signature"));
      byte[] hotKesVkey = Sum6Kes.verificationKey(Sum6Kes.genKey(pool.kesSeed()));
      assertTrue(
          Sum6Kes.verify(
              hotKesVkey, 3, MithrilSignerWire.vkPopBytes(vkPop[0], vkPop[1]), kesSig),
          "the KES signature over the 192-byte vk‖pop verifies at evolution 3");
      byte[] k1 = Arrays.copyOfRange(vkPop[1], 0, 48);
      assertTrue(
          MithrilBls.verify(k1, vkPop[0], "PoP".getBytes(StandardCharsets.US_ASCII)),
          "the proof of possession's signature component is valid under the registered vk");

      // ---- The single signature verifies via bean's own crypto at the exact preimage. ----
      Map<?, ?> sigMsg = (Map<?, ?>) MithrilJson.parse(agg.signaturesBody);
      Map<?, ?> cdb = (Map<?, ?>) ((Map<?, ?>) sigMsg.get("entity_type")).get("CardanoDatabase");
      assertEquals(1L, ((Long) cdb.get("immutable_file_number")).longValue(), "signed the sealed chunk");

      byte[] beanVk = custody.verificationKey(epoch);
      ProtocolMessage message =
          MithrilSingleSignature.cardanoDatabaseMessage(
              epoch, rootFromContext, NEXT_AVK_HEX, NEXT_PARAMS_JSON);
      assertEquals(
          message.computeHash(), sigMsg.get("signed_message"), "wire signed_message is bean's");

      MithrilAvk.Avk avk =
          MithrilAvk.build(List.of(new MithrilAvk.Party(beanVk, 700L)));
      byte[] msgp =
          concat(message.computeHash().getBytes(StandardCharsets.US_ASCII), avk.root());
      Map<?, ?> single =
          (Map<?, ?>) MithrilSignerWire.parseHexJson((String) sigMsg.get("signature"));
      byte[] sigma = toBytes(single.get("sigma"));
      assertTrue(
          MithrilBls.verify(sigma, beanVk, msgp),
          "bean's own verify accepts the single signature at signed_message ‖ avk_root");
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
      RecordingAggregator agg1 = aggregatorFor(pool, custody1, epoch);
      BeanMithrilChainObserver observer1 =
          new BeanMithrilChainObserver(tracker, db, MAINNET, () -> Era.CONWAY, Optional::empty);
      MithrilSignerLoop loop1 =
          new MithrilSignerLoop(
              observer1, agg1, custody1, liveContext(observer1, agg1, db, pool, kesSlot),
              new MithrilSignerLoop.Config(Duration.ofSeconds(1), true));
      assertEquals(MithrilSignerLoop.TickOutcome.REGISTERED, loop1.tick());
      String vkHex1 =
          (String) ((Map<?, ?>) MithrilJson.parse(agg1.registerBody)).get("verification_key");

      // --- process 2: a fresh keystore + custody over the SAME dir (a restart) ---
      MithrilSignerKeyCustody custody2 = custody(pool, new MithrilSignerKeyStore(keysDir));
      RecordingAggregator agg2 = aggregatorFor(pool, custody2, epoch);
      BeanMithrilChainObserver observer2 =
          new BeanMithrilChainObserver(tracker, db, MAINNET, () -> Era.CONWAY, Optional::empty);
      MithrilSignerLoop loop2 =
          new MithrilSignerLoop(
              observer2, agg2, custody2, liveContext(observer2, agg2, db, pool, kesSlot),
              new MithrilSignerLoop.Config(Duration.ofSeconds(1), true));
      assertEquals(MithrilSignerLoop.TickOutcome.REGISTERED, loop2.tick());
      String vkHex2 =
          (String) ((Map<?, ?>) MithrilJson.parse(agg2.registerBody)).get("verification_key");

      assertEquals(
          vkHex1,
          vkHex2,
          "after a restart the signer re-registers the IDENTICAL BLS key (warm-up continuity)");
      assertArrayEquals(
          custody1.verificationKey(epoch),
          custody2.verificationKey(epoch),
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
      MithrilSignerKeyCustody custody = custody(pool, new MithrilSignerKeyStore(tempDir.resolve("k")));
      RecordingAggregator agg = aggregatorFor(pool, custody, epoch);
      agg.fail = true; // the aggregator is unreachable
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(tracker, db, MAINNET, () -> Era.CONWAY, Optional::empty);
      MithrilSignerLoop loop =
          new MithrilSignerLoop(
              observer, agg, custody,
              liveContext(observer, agg, db, pool, 3L * HeaderMonitor.SLOTS_PER_KES_PERIOD),
              new MithrilSignerLoop.Config(Duration.ofSeconds(1), true));

      // Every tick is caught inside the loop — a throw would escape here and fail the test.
      assertEquals(MithrilSignerLoop.TickOutcome.ERROR, loop.tick(), "a down aggregator ⇒ ERROR");
      assertEquals(MithrilSignerLoop.TickOutcome.ERROR, loop.tick(), "…and it retries, never fatal");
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
      MithrilSignerKeyCustody custody = custody(pool, new MithrilSignerKeyStore(tempDir.resolve("k")));
      RecordingAggregator agg = aggregatorFor(pool, custody, epoch);
      BeanMithrilChainObserver observer =
          new BeanMithrilChainObserver(tracker, db, MAINNET, () -> Era.CONWAY, Optional::empty);
      LiveSignerContext context =
          liveContext(observer, agg, db, pool, 3L * HeaderMonitor.SLOTS_PER_KES_PERIOD);

      assertTrue(
          context.registrationRejectionReason(epoch).isPresent(),
          "the σ gate returns a reason when the pool has no stake");

      MithrilSignerLoop loop =
          new MithrilSignerLoop(
              observer, agg, custody, context,
              new MithrilSignerLoop.Config(Duration.ofSeconds(1), true));
      assertEquals(
          MithrilSignerLoop.TickOutcome.REGISTRATION_BLOCKED,
          loop.tick(),
          "a pool with no σ is fail-closed — never registered");
      assertNull(agg.registerBody, "the wrong-σ key was never submitted");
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
