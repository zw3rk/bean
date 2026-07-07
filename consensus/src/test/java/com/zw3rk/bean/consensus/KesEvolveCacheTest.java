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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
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
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Task #179 / KE-1 — the KES hot key's per-period evolved-key cache. The forward-secure {@code
 * Sum6KES} key must be evolved to the current KES period before it can sign a forged block; the
 * cost of doing so from a base seed is period-many hash-chain steps (the ~30 ms startup catch-up
 * {@link ForgeLoop#warmKesKey} pre-pays off the forge path, #73). Within a single KES period the
 * evolved key is identical across every forge, so the forge must <em>reuse</em> the cached evolved
 * key rather than re-evolve.
 *
 * <p>These tests lock in that {@link ForgeLoop} caches the last-evolved key ({@code kesKey} at
 * {@code kesKeyPeriod}) and only ever steps it <em>forward</em>: a same-period forge does zero
 * {@link Sum6Kes#update} steps, an advanced-period forge steps forward by exactly the delta, the
 * cached key is byte-identical to a fresh from-base evolution to that period, the resulting
 * signature verifies against the opcert, and — the hard forward-security constraint — an earlier
 * period is never re-signed after the key has evolved past it. A regression that reintroduced a
 * per-forge from-base re-evolution (period-proportional {@code kes_evolve}) would fail {@link
 * #sameKesPeriodForgesReuseTheCachedKeyWithNoReEvolution}.
 */
final class KesEvolveCacheTest {

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // Preview / Preprod / Mainnet
  // The deterministic KES seed the loop under test is built from, so a test can independently
  // regenerate the base key and evolve it from period 0 to compare byte-for-byte.
  private static final int KES_SEED_BYTE = 1;

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  /** A fresh loop over an empty ChainDB with deterministic pool keys (opcert at KES period 0). */
  private static ForgeLoop freshLoop(Path dir) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(KES_SEED_BYTE, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    return new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, 10, 0);
  }

  /**
   * A base {@code Sum6KES} key freshly evolved from period 0 to {@code period} (the from-base
   * path).
   */
  private static Sum6Kes.SignKey freshKeyAtPeriod(int period) {
    Sum6Kes.SignKey k = Sum6Kes.genKey(bytes(KES_SEED_BYTE, Sum6Kes.SEED_SIZE));
    for (int p = 0; p < period; p++) {
      k = Sum6Kes.update(k, p); // update() consumes the passed key; only the returned one is valid
    }
    return k;
  }

  /** The raw {@code header_body} bytes of a forged {@code [header_body, kes_signature]} header. */
  private static byte[] headerBodyOf(byte[] header) {
    CborReader r = new CborReader(MemorySegment.ofArray(header));
    r.readArrayHeader();
    return r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
  }

  /**
   * The {@code kes_signature} byte string of a forged {@code [header_body, kes_signature]} header.
   */
  private static byte[] kesSignatureOf(byte[] header) {
    CborReader r = new CborReader(MemorySegment.ofArray(header));
    r.readArrayHeader();
    r.readRawItem(); // header_body
    return r.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }

  private static final byte[] NONCE = bytes(4, 32);
  private static final Ratio ONE = Ratio.of(1, 1); // f = σ = 1 ⇒ every slot leads

  @Test
  void sameKesPeriodForgesReuseTheCachedKeyWithNoReEvolution(@TempDir Path dir) throws IOException {
    // The heart of KE-1: within one KES period every forge signs the SAME evolved key, so after the
    // key first reaches the period NO further Sum6Kes.update steps run — kes_evolve is ~0, never a
    // per-forge from-base re-evolution (which would be period-many steps, the observed pathology).
    ForgeLoop loop = freshLoop(dir);
    long base = 5 * SLOTS_PER_KES_PERIOD; // KES period 5

    // Warm to period 5 off the forge path: 5 forward steps from the base key.
    assertEquals(5, loop.warmKesKey(base + 10), "warms from period 0 to 5 ⇒ 5 evolutions");
    assertEquals(5, loop.kesKeyPeriod(), "the cache now stands at period 5");
    assertEquals(5L, loop.kesEvolutions(), "exactly 5 forward hash-chain steps so far");

    // Three forges, all in period 5. The FIRST already finds the key at period 5 (warmed), so none
    // of them evolves — the evolution counter is frozen at 5 across all three.
    for (long slot : new long[] {base + 100, base + 5_000, base + 99_000}) {
      assertTrue(loop.forgeSlot(slot, NONCE, ONE, ONE).isPresent(), "leads slot " + slot);
      assertEquals(5, loop.kesKeyPeriod(), "the cache stays at period 5");
      assertEquals(
          5L,
          loop.kesEvolutions(),
          "no additional evolution — the cached key is reused (slot " + slot + ")");
    }
  }

  @Test
  void firstForgeInAPeriodEvolvesFromTheCacheNotFromBase(@TempDir Path dir) throws IOException {
    // Without a warm, the FIRST forge must still not re-derive from a base seed each time: it
    // evolves the cached (base) key forward once to the slot's period, and every LATER same-period
    // forge reuses it. The counter equals the period reached, then is frozen.
    ForgeLoop loop = freshLoop(dir);
    long base = 7 * SLOTS_PER_KES_PERIOD; // KES period 7
    assertEquals(0L, loop.kesEvolutions(), "no evolution before the first forge");

    assertTrue(loop.forgeSlot(base + 1, NONCE, ONE, ONE).isPresent(), "first forge in period 7");
    assertEquals(7, loop.kesKeyPeriod(), "the first forge evolved the cache to period 7");
    assertEquals(7L, loop.kesEvolutions(), "7 forward steps from base to period 7, once");

    assertTrue(loop.forgeSlot(base + 2, NONCE, ONE, ONE).isPresent(), "second forge in period 7");
    assertEquals(
        7L, loop.kesEvolutions(), "the second same-period forge reuses the cache — still 7 steps");
  }

  @Test
  void cachedEvolvedKeyIsByteIdenticalToAFreshFromBaseEvolution(@TempDir Path dir)
      throws IOException {
    // The cached key must be byte-identical to a key freshly evolved from the base seed to the same
    // period. Proof without exposing secret material: the KES signature over the forged header_body
    // is deterministic, so a from-base key signs the SAME bytes to the SAME 448-byte signature iff
    // the two keys are byte-identical.
    ForgeLoop loop = freshLoop(dir);
    long slot = 5 * SLOTS_PER_KES_PERIOD + 42; // relative KES period 5 (opcert period 0)

    ForgeLoop.Forged forged = loop.forgeSlot(slot, NONCE, ONE, ONE).orElseThrow();
    assertEquals(5, loop.kesKeyPeriod(), "the loop signed at relative period 5");

    byte[] headerBody = headerBodyOf(forged.header());
    byte[] cachedSig = kesSignatureOf(forged.header());
    byte[] fromBaseSig = Sum6Kes.sign(freshKeyAtPeriod(5), 5, headerBody);
    assertArrayEquals(
        fromBaseSig,
        cachedSig,
        "the cached evolved key produces the same signature as a fresh from-base evolution");
    // And it verifies against the opcert's hot KES vkey at exactly period 5.
    byte[] kesVkey = Sum6Kes.verificationKey(freshKeyAtPeriod(0));
    assertTrue(
        Sum6Kes.verify(kesVkey, 5, headerBody, cachedSig),
        "the cached-key signature verifies at period 5");
  }

  @Test
  void evolvesForwardExactlyOneStepAcrossAPeriodBoundary(@TempDir Path dir) throws IOException {
    // Crossing one KES-period boundary evolves the cache FORWARD by exactly one step (from the
    // cached key, not from base) and lands on the right key — its signature matches a fresh
    // from-base evolution to the new period.
    ForgeLoop loop = freshLoop(dir);
    long p5 = 5 * SLOTS_PER_KES_PERIOD;
    long p6 = 6 * SLOTS_PER_KES_PERIOD;

    loop.forgeSlot(p5 + 7, NONCE, ONE, ONE).orElseThrow();
    assertEquals(5L, loop.kesEvolutions(), "reached period 5 in 5 steps");

    ForgeLoop.Forged atSix = loop.forgeSlot(p6 + 7, NONCE, ONE, ONE).orElseThrow();
    assertEquals(6, loop.kesKeyPeriod(), "advanced to period 6");
    assertEquals(6L, loop.kesEvolutions(), "exactly one forward step across the boundary (5 → 6)");

    byte[] headerBody = headerBodyOf(atSix.header());
    byte[] sig = kesSignatureOf(atSix.header());
    assertArrayEquals(
        Sum6Kes.sign(freshKeyAtPeriod(6), 6, headerBody),
        sig,
        "the forward-evolved key equals a fresh from-base evolution to period 6");
    assertTrue(
        Sum6Kes.verify(Sum6Kes.verificationKey(freshKeyAtPeriod(0)), 6, headerBody, sig),
        "the period-6 signature verifies");
  }

  @Test
  void forgedHeaderVerifiesAndTheSignatureIsBoundToItsPeriod(@TempDir Path dir) throws IOException {
    // The forged header passes full header validation (opcert chain-of-trust + KES + VRF), and the
    // KES signature is period-bound: it verifies ONLY at the period it was produced for — the
    // forward-security guarantee that a period's key signs that period alone.
    ForgeLoop loop = freshLoop(dir);
    long slot = 9 * SLOTS_PER_KES_PERIOD + 3; // relative period 9
    ForgeLoop.Forged forged = loop.forgeSlot(slot, NONCE, ONE, ONE).orElseThrow();

    assertTrue(
        HeaderValidator.verify(forged.header(), NONCE, ONE, ONE, SLOTS_PER_KES_PERIOD),
        "the forged header verifies (opcert + KES + VRF)");

    byte[] headerBody = headerBodyOf(forged.header());
    byte[] sig = kesSignatureOf(forged.header());
    byte[] kesVkey = Sum6Kes.verificationKey(freshKeyAtPeriod(0));
    assertTrue(Sum6Kes.verify(kesVkey, 9, headerBody, sig), "verifies at its own period 9");
    assertFalse(
        Sum6Kes.verify(kesVkey, 8, headerBody, sig), "does NOT verify at an earlier period 8");
    assertFalse(
        Sum6Kes.verify(kesVkey, 10, headerBody, sig), "does NOT verify at a later period 10");
  }

  @Test
  void refusesToReSignAnEarlierPeriodAfterEvolvingForward(@TempDir Path dir) throws IOException {
    // Hard forward-security constraint: once the key has evolved forward to period P, a slot
    // mapping
    // to an EARLIER period must never be signed (the spent period's material is gone). The forge is
    // refused as KES_EXPIRED, the chain is untouched, and no backward evolution is attempted.
    ForgeLoop loop = freshLoop(dir);
    long p5 = 5 * SLOTS_PER_KES_PERIOD;

    ForgeLoop.Forged atFive = loop.forgeSlot(p5 + 1, NONCE, ONE, ONE).orElseThrow();
    assertEquals(5, loop.kesKeyPeriod(), "evolved forward to period 5");
    long evolutionsAfterFive = loop.kesEvolutions();

    // A slot back in period 4 leads (f = σ = 1) and is inside the opcert window, but the key is
    // already past period 4 — it must be refused, not re-signed with a resurrected earlier key.
    long p4 = 4 * SLOTS_PER_KES_PERIOD;
    Optional<ForgeLoop.Forged> stale = loop.forgeSlot(p4 + 1, NONCE, ONE, ONE);
    assertFalse(
        stale.isPresent(), "an earlier KES period is never re-signed after evolving past it");
    assertEquals(
        ForgeLoop.OutcomeReason.KES_EXPIRED,
        loop.lastDecision().reason(),
        "the earlier-period slot is skipped as KES_EXPIRED");
    assertEquals(5, loop.kesKeyPeriod(), "the cache never steps backward");
    assertEquals(
        evolutionsAfterFive, loop.kesEvolutions(), "no (backward) evolution was performed");

    // The chain tip is still the period-5 block — the stale slot appended nothing.
    ChainDb chainDb = loop.chainDb();
    assertArrayEquals(
        atFive.hash(),
        chainDb.tip().orElseThrow().hash(),
        "the tip is untouched by the stale slot");
  }
}
