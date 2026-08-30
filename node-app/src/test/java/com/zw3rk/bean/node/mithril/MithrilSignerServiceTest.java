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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The fail-safe configuration guards of {@link MithrilSignerService#startIfEnabled}. Every
 * misconfiguration must return empty (the node runs normally) rather than throw or start a signer —
 * the signer never destabilises the node. The happy path (a real forge key dir → a running loop) is
 * exercised end-to-end by {@link MithrilSignerLiveWiringTest}; here we pin that each guard bows out.
 */
final class MithrilSignerServiceTest {

  @TempDir Path tempDir;

  // A minimal σ source (the abstract method only) — never consulted on the bow-out paths.
  private static final PoolDistributionSource STAKE =
      new PoolDistributionSource() {
        @Override
        public Optional<PoolDistribution> poolDistributionForEpoch(long epoch) {
          return Optional.empty();
        }
      };

  private static final String VALID_PARTY_ID =
      PoolIdBech32.toBech32(HexFormat.of().formatHex(new byte[28]));

  private Optional<MithrilSignerLoop> start(
      boolean enabled, String aggregator, String partyId, PoolDistributionSource stake,
      List<Path> poolKeysDirs) {
    return startOnNetwork(enabled, aggregator, partyId, stake, poolKeysDirs, 764_824_073L);
  }

  private Optional<MithrilSignerLoop> startOnNetwork(
      boolean enabled,
      String aggregator,
      String partyId,
      PoolDistributionSource stake,
      List<Path> poolKeysDirs,
      long networkMagic) {
    try (ImmutableDb db = new ImmutableDb(tempDir.resolve("imm-" + System.nanoTime()))) {
      return MithrilSignerService.startIfEnabled(
          enabled,
          aggregator,
          partyId,
          stake,
          db,
          networkMagic,
          poolKeysDirs,
          () -> 0L,
          tempDir);
    }
  }

  @Test
  void disabledStartsNothing() {
    assertTrue(start(false, "http://x", VALID_PARTY_ID, STAKE, List.of(tempDir)).isEmpty());
  }

  @Test
  void blankAggregatorOrPartyIdBowsOut() {
    assertTrue(start(true, "  ", VALID_PARTY_ID, STAKE, List.of(tempDir)).isEmpty());
    assertTrue(start(true, "http://x", null, STAKE, List.of(tempDir)).isEmpty());
  }

  @Test
  void missingStakeSourceBowsOut() {
    assertTrue(start(true, "http://x", VALID_PARTY_ID, null, List.of(tempDir)).isEmpty());
  }

  @Test
  void missingPoolKeysBowsOut() {
    assertTrue(start(true, "http://x", VALID_PARTY_ID, STAKE, List.of()).isEmpty());
  }

  @Test
  void invalidPartyIdBowsOut() {
    assertTrue(start(true, "http://x", "not-a-pool-id", STAKE, List.of(tempDir)).isEmpty());
  }

  @Test
  void poolKeysThatDoNotLoadBowOut() {
    // A dir with no key files → PoolKeys.loadFrom throws → the service refuses (no mismatched id).
    assertTrue(
        start(true, "http://x", VALID_PARTY_ID, STAKE, List.of(tempDir.resolve("no-keys")))
            .isEmpty());
  }

  /**
   * A minimal, real, loadable pool-key dir ({@code PoolKeys.loadFrom}'s stock three-file contract:
   * {@code kes.skey}/{@code vrf.skey}/{@code opcert.cert}) — needed so {@code
   * signerRefusesUnverifiedChunkGeometry} actually reaches the chunk-geometry guard rather than
   * bowing out earlier for the unrelated reason {@link #poolKeysThatDoNotLoadBowOut} already covers.
   */
  private static String writeMinimalPoolKeyDir(Path dir) {
    try {
      Files.createDirectories(dir);
      Sum6Kes.SignKey kesKey = Sum6Kes.genKey(new byte[Sum6Kes.SEED_SIZE]);
      byte[] kesVkey = Sum6Kes.verificationKey(kesKey);
      byte[] coldSecret = new byte[Ed25519.SECRET_KEY_SIZE];
      Arrays.fill(coldSecret, (byte) 0x07);
      byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
      SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(new byte[SodiumVrf.SEED_SIZE]);
      OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 7, 3);

      writeEnvelope(dir.resolve("kes.skey"), byteStringCbor(Sum6Kes.serialize(kesKey)));
      writeEnvelope(dir.resolve("vrf.skey"), byteStringCbor(vrf.secretKey()));
      byte[] opcertCbor =
          new CborWriter()
              .writeArrayHeader(2)
              .writeArrayHeader(4)
              .writeBytes(opcert.hotKesVKey())
              .writeUInt(opcert.counter())
              .writeUInt(opcert.kesPeriod())
              .writeBytes(opcert.coldSignature())
              .writeBytes(coldVkey)
              .toByteArray();
      writeEnvelope(dir.resolve("opcert.cert"), opcertCbor);
      return PoolIdBech32.toBech32(HexFormat.of().formatHex(Blake2b.hash224(coldVkey)));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static byte[] byteStringCbor(byte[] raw) {
    return new CborWriter().writeBytes(raw).toByteArray();
  }

  private static void writeEnvelope(Path file, byte[] cbor) throws IOException {
    Files.writeString(file, "{\"cborHex\":\"" + HexFormat.of().formatHex(cbor) + "\"}");
  }

  @Test
  void signerRefusesUnverifiedChunkGeometry() {
    // Magic 164 is the Leios proto-devnet — not mainnet/preprod/preview. EpochSchedule.networkName
    // maps EVERY unknown magic (many non-mithril callers rely on this fallback) to "preview", so
    // without this guard the signer would silently adopt PREVIEW's ImmutableDB chunk geometry for a
    // network that is not preview at all. ImmutableChunkInfo.forNetwork's own verified set is
    // narrower (mainnet/preprod/preview only) — the guard must reject BEFORE reaching that call, not
    // rely on it (it would happily accept "preview").
    //
    // Real, loadable pool keys are used deliberately (not List.of(tempDir), an empty dir): with an
    // empty dir this test would report empty either way — bowing out on missing keys before ever
    // reaching the code this guard protects, exactly as poolKeysThatDoNotLoadBowOut already covers.
    // Only with keys that actually load does "did the guard fire" become the true discriminant: the
    // pre-fix behaviour for magic 164 is not an error at all — it SUCCEEDS, silently adopting preview
    // geometry, which is the actual risk this step closes.
    Path keysDir = tempDir.resolve("real-keys");
    String partyId = writeMinimalPoolKeyDir(keysDir);

    Optional<MithrilSignerLoop> started =
        startOnNetwork(true, "http://x", partyId, STAKE, List.of(keysDir), 764_824_073L);
    assertTrue(
        started.isPresent(), "sanity: the same key material starts fine on a verified magic");
    started.get().stopAndJoin(java.time.Duration.ofSeconds(1));

    assertTrue(
        startOnNetwork(true, "http://x", partyId, STAKE, List.of(keysDir), 164L).isEmpty(),
        "an unverified network magic must refuse to start the signer, not silently adopt preview"
            + " chunk geometry");
  }
}
