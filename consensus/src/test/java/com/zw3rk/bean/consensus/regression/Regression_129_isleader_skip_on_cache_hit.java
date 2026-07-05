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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * #129 forge speed lever L1: on a leader-VRF cache <b>HIT</b> {@link ForgeLoop#forgeSlot} must set
 * {@code led=true} and <b>skip</b> the live {@link BlockForge#isLeader} recompute. A hit is proof
 * of leadership: the #75 leadership schedule returns this pool's cert for a {@code (slot,
 * epochNonce, vrfKey)} <em>only</em> because it ELECTED the pool there, and it decided that with
 * the identical {@code isLeader(evaluateVrf(...))} over the <em>same frozen</em> σ + f the forge
 * passes — so {@code isLeader(cert, sigma, f)} is provably true on a hit. Recomputing it on every
 * forge (~100 % hit rate live) is pure waste on the announce-critical path (the residual vrf-stage
 * fixed-point leader-value comparison, after the native prove is already cache-skipped).
 *
 * <p>Synthetic ground truth (no oracle): a <em>poison</em> cert whose leader value is (certainly)
 * above a tiny threshold is NOT a leader by construction — {@code isLeader(poison, σ, f)} is
 * asserted false — yet a cache HIT serving it must still forge, which is only possible if the
 * recompute was skipped. The byte-identity and cache-miss guards pin that the change touches only
 * <em>whether</em> {@code isLeader} runs on a hit, never the forged bytes nor the miss path.
 */
final class Regression_129_isleader_skip_on_cache_hit {

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // Preview

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  /**
   * The deterministic VRF secret key of {@link #freshLoop} (same seed), for a genuine-cert prove.
   */
  private static byte[] vrfSecretKey() {
    return SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE)).secretKey();
  }

  /** A fresh forge loop over an empty ChainDB with deterministic pool keys (Conway major 10). */
  private static ForgeLoop freshLoop(Path dir) throws IOException {
    Files.createDirectories(dir);
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    return new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, 10, 0);
  }

  /** The vrf_cert = [output, proof] out of a forged {@code [header_body, kes_signature]} header. */
  private static byte[][] vrfCertOf(byte[] header) {
    CborReader r = new CborReader(MemorySegment.ofArray(header));
    r.readArrayHeader(); // [header_body, kes_signature]
    byte[] hb = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    CborReader h = new CborReader(MemorySegment.ofArray(hb));
    h.readArrayHeader(); // 10-field header_body
    h.readUInt(); // block_number
    h.readUInt(); // slot
    h.readRawItem(); // prev_hash (null at genesis, or bytes)
    h.readByteString(); // issuer_vkey
    h.readByteString(); // vrf_vkey
    h.readArrayHeader(); // vrf_cert = [output, proof]
    byte[] output = h.readByteString().toArray(ValueLayout.JAVA_BYTE);
    byte[] proof = h.readByteString().toArray(ValueLayout.JAVA_BYTE);
    return new byte[][] {output, proof};
  }

  @Test
  void cacheHitForgesWithoutRecomputingIsLeader(@TempDir Path dir) throws IOException {
    // The discriminating case (RED before #129, GREEN after). A "poison" cert whose leader value is
    // astronomically certainly above a tiny threshold does NOT lead — isLeader is provably false —
    // so before #129 the forge recomputed isLeader(poison)=false on the HIT and VETOED (empty).
    // With
    // #129 the hit short-circuits led=true and the block is forged carrying the cached cert.
    ForgeLoop loop = freshLoop(dir);
    byte[] nonce = bytes(4, 32);
    Ratio sigma = Ratio.of(1, 1);
    Ratio f = Ratio.of(1, 1_000_000_000L); // threshold ≈ 1e-9: a hash leader value ≫ f ⇒ not led

    byte[] output = new byte[64];
    Arrays.fill(output, (byte) 0xFF);
    byte[] proof = new byte[80];
    Arrays.fill(proof, (byte) 0x22);
    BlockForge.VrfCert poison = new BlockForge.VrfCert(output, proof);
    // Ground truth: a live recompute on this cert WOULD veto — so a forge proves the recompute was
    // skipped, not that the cert happened to lead.
    assertFalse(
        BlockForge.isLeader(poison, sigma, f),
        "ground truth: the poison cert does not lead at f≈1e-9 (a recompute would veto)");

    loop.setLeaderVrfCache((s, n, k) -> Optional.of(poison)); // a genuine schedule HIT

    Optional<ForgeLoop.Forged> forged = loop.forgeSlot(100, nonce, sigma, f);
    assertTrue(
        forged.isPresent(),
        "a cache HIT forges even though isLeader(cert) is false ⇒ forgeSlot skipped the recompute");
    assertArrayEquals(
        output, vrfCertOf(forged.get().header())[0], "the forged header carries the cached cert");
  }

  @Test
  void cacheHitOutputIsByteIdenticalToTheRecomputePath(@TempDir Path dir) throws IOException {
    // Zero behaviour change: at f=σ=1 both paths lead + forge, and the HIT path (cache serves the
    // GENUINE cert) must yield a block byte-identical to the recompute path (LeaderVrfCache.NONE
    // re-proves the VRF + recomputes isLeader). #129 changes only WHETHER isLeader runs, never
    // bytes.
    byte[] nonce = bytes(4, 32);
    Ratio f = Ratio.of(1, 1);
    Ratio sigma = Ratio.of(1, 1);

    ForgeLoop hit = freshLoop(dir.resolve("hit"));
    BlockForge.VrfCert genuine = BlockForge.evaluateVrf(100, nonce, vrfSecretKey());
    hit.setLeaderVrfCache((s, n, k) -> Optional.of(genuine)); // the schedule's genuine cert ⇒ HIT
    ForgeLoop.Forged a = hit.forgeSlot(100, nonce, sigma, f).orElseThrow();

    ForgeLoop recompute =
        freshLoop(dir.resolve("recompute")); // NONE ⇒ re-prove + recompute isLeader
    ForgeLoop.Forged b = recompute.forgeSlot(100, nonce, sigma, f).orElseThrow();

    assertArrayEquals(
        b.header(), a.header(), "the cache-hit header is byte-identical to recompute");
    assertArrayEquals(b.block(), a.block(), "…the whole block is byte-identical");
    assertArrayEquals(b.hash(), a.hash(), "…and the block hash");
  }

  @Test
  void cacheMissStillEvaluatesLiveIsLeader(@TempDir Path dir) throws IOException {
    // The miss/fallback path is UNCHANGED: the live isLeader still governs. A non-leading σ vetoes
    // (empty); a leading σ forges. Guards against a regression that hard-codes led=true on a miss.
    byte[] nonce = bytes(4, 32);

    ForgeLoop missNonLeader = freshLoop(dir.resolve("a"));
    missNonLeader.setLeaderVrfCache((s, n, k) -> Optional.empty()); // MISS ⇒ recompute
    assertFalse(
        missNonLeader.forgeSlot(100, nonce, Ratio.ZERO, Ratio.of(1, 1)).isPresent(),
        "MISS + zero stake ⇒ isLeader runs and vetoes (no forge)");

    ForgeLoop missLeader = freshLoop(dir.resolve("b"));
    missLeader.setLeaderVrfCache((s, n, k) -> Optional.empty());
    assertTrue(
        missLeader.forgeSlot(100, nonce, Ratio.of(1, 1), Ratio.of(1, 1)).isPresent(),
        "MISS + f=σ=1 ⇒ isLeader runs and elects (forge)");
  }
}
