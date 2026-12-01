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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.LeaderElection;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.forge.PoolKeys;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesisInjection;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Regression for the 2-bean from-genesis devnet (magic 42) that forged <b>no</b> block: every slot,
 * for both pools, {@link BlockForge#isLeader} returned false even though σ was seeded and the forge
 * vetoes all passed. With σ = 0.5 and f = 0.05 the per-slot lead probability is ≈ 2.53 %, so over
 * 20 000 slots a sole producer should win hundreds of slots; zero leads is a real bug, not
 * variance.
 *
 * <p>This drives the EXACT genesis leadership path the live node uses — {@link
 * FullNodeMain#buildLedgerStateTracker} (genesis branch), {@link ProducerWiring}'s σ lookup, the
 * neutral epoch nonce ({@link Nonce#NEUTRAL}), and the real {@code create-testnet-data} VRF/cold
 * keys ({@link PoolKeys#loadFrom}) — over the real devnet artifacts. It needs the native draft-03
 * VRF (libsodium), so it lives in {@code integrationTest}.
 *
 * <p>Fixtures: the magic-42 {@code shelley-genesis.json} + pool1/pool2 key dirs are committed under
 * {@code src/integrationTest/resources/devnet/dev2bean} (the {@code create-testnet-data} output the
 * live 2-bean devnet runs); the test self-skips if they are absent.
 */
final class GenesisLeadershipForgeIT {

  private static final HexFormat HEX = HexFormat.of();

  /** How many slots of leader election to evaluate (≈ epoch 0 of a 432 000-slot epoch). */
  private static final int SLOTS = 20_000;

  /**
   * Locate the committed devnet fixtures (resolved robustly from {@code user.dir}: the
   * integrationTest task runs with the node-app dir or the worktree root as cwd).
   */
  private static Path fixtures() {
    Path here = Path.of(System.getProperty("user.dir"));
    for (Path base : new Path[] {here, here.getParent()}) {
      Path candidate = base.resolve("node-app/src/integrationTest/resources/devnet/dev2bean");
      if (Files.isDirectory(candidate)) {
        return candidate;
      }
      Path alt = base.resolve("src/integrationTest/resources/devnet/dev2bean");
      if (Files.isDirectory(alt)) {
        return alt;
      }
    }
    return here.resolve("node-app/src/integrationTest/resources/devnet/dev2bean");
  }

  @Test
  void bothPoolsLeadSlotsFromGenesisSeed() throws IOException {
    Path root = fixtures();
    Assumptions.assumeTrue(Files.isDirectory(root), "magic-42 devnet fixtures absent — " + root);

    String genesisJson = Files.readString(root.resolve("shelley-genesis.json"));
    ShelleyGenesis genesis = ShelleyGenesis.parse(genesisJson);

    // Build the ledger-state tracker EXACTLY as the live node does on the genesis branch. The
    // snapshotUtxo argument is ignored on that branch (snapshotStateBytes == null), so pass null.
    LedgerStateTracker tracker =
        FullNodeMain.buildLedgerStateTracker(
            /* snapshotStateBytes */ null,
            /* snapshotUtxo */ null,
            /* network */ "leios",
            /* magic */ 42L,
            Optional.of(genesis),
            ShelleyGenesisInjection.parse(genesisJson));
    Assumptions.assumeTrue(tracker != null, "genesis tracker disabled (see stderr)");

    // The genesis epoch nonce the producer feeds the VRF: the NEUTRAL nonce's value (empty array on
    // the genesis path — seedNonces are all NEUTRAL, seedEpoch 0, followEpochNonce null ⇒
    // epochNonce = nonces.epoch().value()). cardano-base omits the neutral nonce bytes (does NOT
    // zero-fill), so this is the empty byte[] — the exact bytes BlockProducer.produce passes.
    byte[] neutralNonce = Nonce.NEUTRAL.value();
    System.out.printf(
        "neutral epoch nonce: length=%d bytes=%s%n",
        neutralNonce.length, HEX.formatHex(neutralNonce));

    // The active-slot coefficient f, read from the genesis exactly as ProducerWiring does.
    Ratio f = Ratio.fromDouble(genesis.activeSlotsCoeff());
    System.out.printf("activeSlotsCoeff f = %s (%s)%n", genesis.activeSlotsCoeff(), f);

    // The genesis distribution's pool ids, for the σ filter diagnostic.
    Optional<PoolDistribution> pd = tracker.poolDistributionForEpoch(0L);
    Assumptions.assumeTrue(pd.isPresent(), "no genesis distribution for epoch 0");
    System.out.println("distribution pool ids:");
    for (PoolDistribution.PoolStake p : pd.get().pools()) {
      System.out.printf(
          "  poolId=%s σ=%s/%s totalStake=%d%n",
          HEX.formatHex(p.poolId()), p.stakeNumerator(), p.stakeDenominator(), p.totalStake());
    }

    int leadingPools = 0;
    for (String pool : List.of("pool1", "pool2")) {
      Path keysDir = root.resolve("pools-keys").resolve(pool);
      Assumptions.assumeTrue(Files.isDirectory(keysDir), "pool keys absent: " + keysDir);
      // PoolKeys.loadFrom needs the two signing keys, which are never committed (*.skey is
      // gitignored); only the opcert and the verification keys are in the fixture.
      for (String secret : List.of("kes.skey", "vrf.skey")) {
        Assumptions.assumeTrue(
            Files.isRegularFile(keysDir.resolve(secret)),
            "pool signing key absent (gitignored, never committed): " + keysDir.resolve(secret));
      }
      PoolKeys keys = PoolKeys.loadFrom(keysDir);

      // The bean pool id, computed EXACTLY as ProducerWiring: Blake2b-224 of the (raw) cold vkey.
      String beanPoolId = HEX.formatHex(Blake2b.hash224(keys.coldVerificationKey()));

      // σ for the bean pool EXACTLY as ProducerWiring (poolDistributionForEpoch(0) filtered by id).
      Ratio sigma =
          tracker.poolDistributionForEpoch(0L).orElseThrow().pools().stream()
              .filter(p -> HEX.formatHex(p.poolId()).equals(beanPoolId))
              .findFirst()
              .map(p -> Ratio.of(p.stakeNumerator(), p.stakeDenominator()))
              .orElse(Ratio.ZERO);

      System.out.printf("%n=== %s ===%n", pool);
      System.out.printf("beanPoolId      = %s%n", beanPoolId);
      System.out.printf("σ (sigma)       = %s%n", sigma);

      // σ must be strictly positive — else the poolId filter / distribution keying is the bug.
      assertTrue(
          sigma.numerator().signum() > 0,
          pool
              + ": σ must be > 0 for the registered genesis pool, but the distribution had no entry"
              + " matching beanPoolId "
              + beanPoolId
              + " — Blake2b-224(cold.vkey) does not equal the genesis staking pool id");

      // Run the REAL VRF over the neutral nonce for slot 0..SLOTS and count leads.
      int leads = 0;
      int printed = 0;
      for (long slot = 0; slot < SLOTS; slot++) {
        BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, neutralNonce, keys.vrfSecretKey());
        boolean led = BlockForge.isLeader(cert, sigma, f);
        if (led) {
          leads++;
        }
        if (printed < 10) {
          BigInteger lv = LeaderElection.leaderValue(cert.output());
          // leaderValue as a fraction of 2^256 (for eyeballing against the threshold 1−(1−f)^σ).
          BigDecimal frac =
              new BigDecimal(lv)
                  .divide(new BigDecimal(LeaderElection.CERT_NAT_MAX), new MathContext(8));
          System.out.printf("  slot=%-6d leaderValue/2^256=%s led=%b%n", slot, frac, led);
          printed++;
        }
      }
      System.out.printf("%s total leads over %d slots = %d%n", pool, SLOTS, leads);
      assertTrue(
          leads > 0,
          pool
              + ": expected hundreds of leads over "
              + SLOTS
              + " slots (p≈2.5%% at σ=0.5,f=0.05) but led 0 — leadership is broken on the"
              + " from-genesis path");
      leadingPools++;
    }
    assertTrue(leadingPools == 2, "both genesis pools must lead some slot");
  }
}
