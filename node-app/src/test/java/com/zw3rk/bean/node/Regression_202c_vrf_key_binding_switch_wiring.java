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

import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.consensus.LeaderElection;
import com.zw3rk.bean.consensus.VrfKeyBinding;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * #202 operator switch, wired end to end: the {@link VrfKeyBinding} posture reaches the multi-peer
 * admission ({@code PeerHeaderValidator.forSnapshot}) and the single-peer {@link HeaderMonitor}
 * through the production crypto,. The header is valid in every respect except that its VRF key is
 * not the one the pool registered (a "ground" key). The VRF keys are chosen so the header also
 * clears the leader-stake threshold (σ = 1), so the only thing that can refuse it is the binding.
 */
final class Regression_202c_vrf_key_binding_switch_wiring {

  private static final long SLOT = 5000;
  private static final byte[] NONCE = fill(32, 4);
  private static final byte[] PREV = fill(32, 0x20);
  private static final Ratio F = Ratio.of(1, 20);
  private static final Sum6Kes.SignKey KES = Sum6Kes.genKey(fill(Sum6Kes.SEED_SIZE, 1));
  private static final byte[] COLD_SECRET = fill(Ed25519.SECRET_KEY_SIZE, 2);
  private static final byte[] COLD_VKEY = Ed25519.derivePublicKey(COLD_SECRET);
  private static final byte[] POOL_ID = Blake2b.hash224(COLD_VKEY);

  /** The key the pool "registered", and a different one it signs with. Both win the slot. */
  private static final Vrf.KeyPair REGISTERED = leaderKey(100);

  private static final Vrf.KeyPair GROUND = leaderKey(300);
  private static final byte[] REGISTERED_HASH = Blake2b.hash256(REGISTERED.verificationKey());

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  /** The first key from {@code from} whose VRF output wins {@link #SLOT} with σ = 1. */
  private static Vrf.KeyPair leaderKey(int from) {
    for (int s = from; s < from + 2000; s++) {
      Vrf.KeyPair k = Vrf.keypairFromSeed(fill(Vrf.SEED_SIZE, s));
      BlockForge.VrfCert cert = BlockForge.evaluateVrf(SLOT, NONCE, k.secretKey());
      if (LeaderElection.isLeader(LeaderElection.leaderValue(cert.output()), Ratio.of(1, 1), F)) {
        return k;
      }
    }
    throw new IllegalStateException("no leader key found");
  }

  private static byte[] forge(Vrf.KeyPair vrf) {
    OperationalCert opcert = OperationalCert.issue(COLD_SECRET, Sum6Kes.verificationKey(KES), 0, 0);
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(SLOT, NONCE, vrf.secretKey());
    byte[] body =
        BlockForge.headerBody(
            1,
            SLOT,
            PREV,
            COLD_VKEY,
            vrf.verificationKey(),
            cert,
            4,
            fill(32, 0x40),
            opcert,
            10,
            0);
    return BlockForge.forgeHeader(body, KES, 0);
  }

  private static PoolDistribution distribution() {
    return new PoolDistribution(
        List.of(new PoolDistribution.PoolStake(POOL_ID, REGISTERED_HASH, 1, 1, 1)), 1L);
  }

  private static PraosNonces nonces() {
    return new PraosNonces(
        new Nonce(NONCE), Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL);
  }

  private static byte[] wire(byte[] header) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    o.writeBytes(new byte[] {(byte) 0x82, 0x06, (byte) 0xd8, 0x18});
    int n = header.length;
    o.writeBytes(
        n < 256 ? new byte[] {0x58, (byte) n} : new byte[] {0x59, (byte) (n >> 8), (byte) n});
    o.writeBytes(header);
    return o.toByteArray();
  }

  private static PraosParams praos() throws Exception {
    try (InputStream in =
        Regression_202c_vrf_key_binding_switch_wiring.class.getResourceAsStream(
            "/genesis/leios-164-shelley-genesis.json")) {
      return PraosParams.resolve(
          164L,
          Optional.of(ShelleyGenesis.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8))));
    }
  }

  /** Multi-peer admission: the production per-peer validator behind a CandidateFragment. */
  private static boolean admitted(byte[] header, VrfKeyBinding binding, boolean sevenArg)
      throws Exception {
    PeerHeaderValidator v =
        sevenArg
            ? PeerHeaderValidator.forSnapshot(
                nonces(),
                0L,
                Map.of(),
                0L,
                distribution(),
                EpochSchedule.fromGenesis(21_600L),
                praos())
            : PeerHeaderValidator.forSnapshot(
                nonces(),
                0L,
                Map.of(),
                0L,
                distribution(),
                EpochSchedule.fromGenesis(21_600L),
                praos(),
                binding);
    return new CandidateFragment(PREV, v, 108).extend(BlockHeader.decode(wire(header)));
  }

  private static HeaderMonitor monitor(VrfKeyBinding binding) {
    HeaderMonitor m =
        new HeaderMonitor(
            nonces(),
            0L,
            EpochSchedule.forNetwork("preview"),
            distribution(),
            Map.of(),
            F,
            HeaderMonitor.randomnessStabilisationWindow(432),
            129_600,
            62);
    if (binding != null) {
      m.setVrfKeyBinding(binding);
    }
    return m;
  }

  @Test
  void honestHeaderIsAdmittedEverywhere() throws Exception {
    byte[] honest = forge(REGISTERED);
    assertTrue(admitted(honest, null, true), "control: the keys do win the slot");
    for (String mode : List.of("enforce", "monitor", "off")) {
      VrfKeyBinding b = VrfKeyBinding.parse(mode);
      assertTrue(admitted(honest, b, false), mode);
      assertTrue(monitor(b).check(BlockHeader.decodeConway(honest)), mode);
      assertEquals(0, b.monitorMismatches(), mode);
    }
  }

  @Test
  void defaultPostureStillRefusesTheGroundKeyHeader() throws Exception {
    byte[] ground = forge(GROUND);
    assertFalse(admitted(ground, null, true), "7-argument forSnapshot (no switch) refuses");
    assertFalse(admitted(ground, null, false), "unset posture refuses");
    VrfKeyBinding enforce = VrfKeyBinding.parse("enforce");
    assertFalse(admitted(ground, enforce, false));
    assertFalse(monitor(null).check(BlockHeader.decodeConway(ground)), "HeaderMonitor default");
    assertFalse(monitor(enforce).check(BlockHeader.decodeConway(ground)));
    assertEquals(0, enforce.monitorMismatches());
  }

  @Test
  void monitorAdmitsAndCountsOnPeerAdmission() throws Exception {
    VrfKeyBinding monitor = VrfKeyBinding.parse("monitor");
    assertTrue(admitted(forge(GROUND), monitor, false));
    assertEquals(1, monitor.monitorMismatches(), "counted once, not once per internal call");
  }

  @Test
  void monitorAdmitsAndCountsOnHeaderMonitor() {
    VrfKeyBinding monitor = VrfKeyBinding.parse("monitor");
    assertTrue(monitor(monitor).check(BlockHeader.decodeConway(forge(GROUND))));
    assertEquals(1, monitor.monitorMismatches());
  }

  @Test
  void offAdmitsWithoutCounting() throws Exception {
    VrfKeyBinding off = VrfKeyBinding.parse("off");
    assertTrue(admitted(forge(GROUND), off, false));
    assertTrue(monitor(off).check(BlockHeader.decodeConway(forge(GROUND))));
    assertEquals(0, off.monitorMismatches());
  }
}
