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

import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The body of {@link VrfSeamWithoutNativeLibraryTest}, run <b>inside a classloader from which
 * {@code crypto-ffi-sodium} has been removed</b>. It is a {@link Runnable} rather than a JUnit test
 * because the caller loads it reflectively and hands it back across the loader boundary through
 * that JDK interface; failures travel as {@link AssertionError}, also a JDK type.
 *
 * <p>Everything it touches — {@link Vrf}, {@link LeadershipScheduleProbe}, {@link BlockForge},
 * {@link LeaderElection} — is reloaded fresh in that loader, so {@code Vrf}'s static backend starts
 * unresolved and no test that ran earlier in this JVM can have latched it.
 */
public final class VrfSeamPayload implements Runnable {

  /** Public no-arg constructor: instantiated reflectively by the isolating test. */
  public VrfSeamPayload() {}

  /**
   * A deterministic, obviously-not-real VRF. The "proof" is 80 bytes of {@code message} folded with
   * a per-key marker and the "output" is 64 bytes derived from the proof by a trivial mix — values
   * libsodium could never produce, so if the consensus path were secretly reaching the native
   * binding this fake's schedule would not match.
   */
  private static final class FakeVrf implements Vrf.Backend {

    private final byte marker;
    private final AtomicInteger proves = new AtomicInteger();
    private final AtomicInteger hashes = new AtomicInteger();

    FakeVrf(int marker) {
      this.marker = (byte) marker;
    }

    @Override
    public Vrf.KeyPair keypairFromSeed(byte[] seed) {
      byte[] vk = new byte[Vrf.PUBLIC_KEY_SIZE];
      byte[] sk = new byte[Vrf.SECRET_KEY_SIZE];
      for (int i = 0; i < vk.length; i++) {
        vk[i] = (byte) (seed[i % seed.length] ^ marker);
      }
      System.arraycopy(seed, 0, sk, 0, Math.min(seed.length, sk.length));
      System.arraycopy(vk, 0, sk, Vrf.SEED_SIZE, vk.length);
      return new Vrf.KeyPair(vk, sk);
    }

    @Override
    public byte[] prove(byte[] secretKey, byte[] message) {
      proves.incrementAndGet();
      byte[] proof = new byte[Vrf.PROOF_SIZE];
      for (int i = 0; i < proof.length; i++) {
        proof[i] = (byte) (message[i % message.length] ^ secretKey[i % secretKey.length] ^ marker);
      }
      return proof;
    }

    @Override
    public Optional<byte[]> verify(byte[] verificationKey, byte[] message, byte[] proof) {
      // Any well-sized proof verifies here; the point is the OUTPUT, which drives leadership.
      if (proof == null || proof.length != Vrf.PROOF_SIZE) {
        return Optional.empty();
      }
      return proofToHash(proof);
    }

    @Override
    public Optional<byte[]> proofToHash(byte[] proof) {
      hashes.incrementAndGet();
      byte[] out = new byte[Vrf.OUTPUT_SIZE];
      for (int i = 0; i < out.length; i++) {
        out[i] = (byte) (proof[i % proof.length] * 31 + i);
      }
      return Optional.of(out);
    }
  }

  /** A second, distinct implementation class — the latch keys on the class, not the instance. */
  private static final class OtherFakeVrf implements Vrf.Backend {

    @Override
    public Vrf.KeyPair keypairFromSeed(byte[] seed) {
      throw new UnsupportedOperationException("never called");
    }

    @Override
    public byte[] prove(byte[] secretKey, byte[] message) {
      throw new UnsupportedOperationException("never called");
    }

    @Override
    public Optional<byte[]> verify(byte[] verificationKey, byte[] message, byte[] proof) {
      throw new UnsupportedOperationException("never called");
    }

    @Override
    public Optional<byte[]> proofToHash(byte[] proof) {
      throw new UnsupportedOperationException("never called");
    }
  }

  private static final long FROM = 4_000_000L;
  private static final long TO = 4_000_128L;

  @Override
  public void run() {
    assertNoNativeModuleHere();
    assertUnarmedSeamFailsLoudly();

    FakeVrf fake = new FakeVrf(0x5a);
    Vrf.setBackend(fake);
    check(
        Vrf.backendName().equals(FakeVrf.class.getName()),
        "the fake backend should be in force, but Vrf reports " + Vrf.backendName());

    byte[] nonce = filled(32, 0x11);
    byte[] vrfSecretKey = filled(Vrf.SECRET_KEY_SIZE, 0x22);
    Ratio sigma = Ratio.of(1, 2); // σ = 1/2
    Ratio f = Ratio.of(1, 2); // f = 1/2 — a genuine mixture of led and un-led slots

    // The production forge predicate, swept over 128 slots by the production probe.
    List<Long> actual =
        LeadershipScheduleProbe.probe(
                new LeadershipScheduleProbe.Request(FROM, TO, nonce, vrfSecretKey, sigma, f))
            .leaderSlots();

    // Independently: the slots the FAKE's bytes dictate. LeaderElection.vrfInput / leaderValue /
    // isLeader are pure JVM (Blake2b + exact FixedPoint), so this expectation is computed without
    // any VRF at all — the only VRF in the comparison is the fake, on the production side.
    List<Long> expected = new ArrayList<>();
    for (long slot = FROM; slot < TO; slot++) {
      byte[] output =
          fake.proofToHash(fake.prove(vrfSecretKey, LeaderElection.vrfInput(slot, nonce)))
              .orElseThrow();
      if (LeaderElection.isLeader(LeaderElection.leaderValue(output), sigma, f)) {
        expected.add(slot);
      }
    }

    check(
        !expected.isEmpty() && expected.size() < (int) (TO - FROM),
        "the fixture must produce a MIXTURE of led and un-led slots, or the comparison could pass"
            + " vacuously; got "
            + expected.size()
            + " of "
            + (TO - FROM));
    check(
        expected.equals(actual),
        "the leadership schedule the production path produced does not match the one the fake VRF"
            + " dictates.\n  expected "
            + expected
            + "\n  actual   "
            + actual);

    // The probe really went through the seam once per slot (the expectation above added one more
    // prove/hash pair per slot of its own).
    int slots = (int) (TO - FROM);
    check(
        fake.proves.get() == 2 * slots && fake.hashes.get() == 2 * slots,
        "expected "
            + (2 * slots)
            + " fake prove/proofToHash calls, got "
            + fake.proves.get()
            + "/"
            + fake.hashes.get());

    assertLatchRefusesAMidRunSwap();
  }

  /**
   * The whole premise: in this classloader the native module does not exist. If it did, a VRF call
   * could silently be served by libsodium and the test would prove nothing.
   */
  private static void assertNoNativeModuleHere() {
    for (String type :
        List.of(
            "com.zw3rk.bean.crypto.sodium.SodiumVrf",
            "com.zw3rk.bean.crypto.sodium.SodiumVrfBackend")) {
      try {
        Class.forName(type, false, VrfSeamPayload.class.getClassLoader());
        throw new AssertionError(
            "the isolating classloader still resolves " + type + "; the seam is not being tested");
      } catch (ClassNotFoundException expected) {
        // exactly what this test needs
      }
    }
  }

  /**
   * With no provider on the classpath and none installed, the consensus path must fail with the
   * facade's actionable message — not with a {@code NoClassDefFoundError} or an {@code
   * UnsatisfiedLinkError} from somewhere deep in the forge. This is also what proves the path goes
   * through {@link Vrf} at all rather than reaching a binding directly.
   */
  private static void assertUnarmedSeamFailsLoudly() {
    try {
      BlockForge.evaluateVrf(1L, filled(32, 0x01), filled(Vrf.SECRET_KEY_SIZE, 0x02));
      throw new AssertionError("expected the unarmed VRF seam to throw");
    } catch (IllegalStateException e) {
      check(
          e.getMessage() != null && e.getMessage().contains("no VRF backend is installed"),
          "unexpected message from the unarmed seam: " + e.getMessage());
    }
  }

  /** The Ed25519/Blake2b latch contract, on this seam: no swapping a relied-upon VRF mid-run. */
  private static void assertLatchRefusesAMidRunSwap() {
    try {
      Vrf.setBackend(new OtherFakeVrf());
      throw new AssertionError("expected the latch to refuse a different backend after first use");
    } catch (IllegalStateException e) {
      check(
          e.getMessage() != null && e.getMessage().contains("latched after first use"),
          "unexpected latch message: " + e.getMessage());
    }
  }

  private static byte[] filled(int length, int value) {
    byte[] out = new byte[length];
    java.util.Arrays.fill(out, (byte) value);
    return out;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
