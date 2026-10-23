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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * LED8-2: a pool re-registration preserves the deposit the original registration paid, and the
 * VRF-key-hash maps survive the checkpoint codec.
 *
 * <p>Before, re-registering a pool overwrote its recorded deposit with the current protocol
 * parameter, so the retirement refund was wrong (upstream {@code Shelley/Rules/Pool.hs:262-306}
 * keeps the original deposit); and the codec dropped the VRF-key-hash maps, so a resumed follower
 * re-judged {@code VRFKeyHashAlreadyRegistered} from an empty set. Now the original deposit is
 * kept, and a state with VRF bookkeeping encodes as an 8-element array that round-trips — while a
 * state without any stays the byte-identical 6-element array.
 */
final class Regression_led8_2_cert_state_reregister_deposit_and_vrf_codec {

  private static final String POOL_A = "aa".repeat(28);
  private static final String VRF_1 = HexFormat.of().formatHex(filled(32, 0x11));
  private static final String VRF_2 = HexFormat.of().formatHex(filled(32, 0x22));

  /**
   * (-) re-registering a pool with a changed protocol deposit keeps the original deposit. Before
   * the fix the recorded deposit followed the parameter, so this fails there and passes here.
   */
  @Test
  void reregistrationPreservesTheOriginalDeposit() {
    CertState registered = CertState.EMPTY.applyCert(poolRegister(VRF_1), 0L, 500_000_000L, 0L);
    CertState reregistered = registered.applyCert(poolRegister(VRF_2), 0L, 400_000_000L, 0L);

    assertEquals(
        500_000_000L,
        reregistered.poolDeposit(POOL_A).orElseThrow(),
        "the re-registration keeps the deposit the original registration paid");
  }

  /**
   * (-) the VRF bookkeeping follows a re-registration: the first key stays active, the second is
   * staged as the future key. Before the fix the deposit assertion above already fails; the maps
   * pin the rotation down.
   */
  @Test
  void reregistrationStagesTheNewVrfKeyAsFuture() {
    CertState registered = CertState.EMPTY.applyCert(poolRegister(VRF_1), 0L, 500_000_000L, 0L);
    CertState reregistered = registered.applyCert(poolRegister(VRF_2), 0L, 400_000_000L, 0L);

    assertEquals(VRF_1, registered.poolVrfKeyHashes().get(POOL_A), "first key is active");
    assertEquals(
        VRF_1, reregistered.poolVrfKeyHashes().get(POOL_A), "the active key does not move");
    assertEquals(
        VRF_2,
        reregistered.poolFutureVrfKeyHashes().get(POOL_A),
        "the re-registration stages the future key");
  }

  /**
   * (-) a state carrying VRF bookkeeping encodes as 8 elements and round-trips byte-identically.
   * Before the fix decode dropped both maps, so the re-encoded form differs and this fails there.
   */
  @Test
  void vrfBookkeepingRoundTripsThroughTheExtendedCodec() {
    CertState reregistered =
        CertState.EMPTY
            .applyCert(poolRegister(VRF_1), 0L, 500_000_000L, 0L)
            .applyCert(poolRegister(VRF_2), 0L, 400_000_000L, 0L);

    byte[] encoded = reregistered.encode();
    assertEquals(8, topLevelArity(encoded), "VRF state: the 8-element array");

    CertState restored = CertState.decode(encoded);
    assertArrayEquals(encoded, restored.encode(), "the extended codec is deterministic");
    assertEquals(VRF_1, restored.poolVrfKeyHashes().get(POOL_A));
    assertEquals(VRF_2, restored.poolFutureVrfKeyHashes().get(POOL_A));
    assertEquals(500_000_000L, restored.poolDeposit(POOL_A).orElseThrow());
  }

  /**
   * (+) a state without VRF bookkeeping keeps the byte-identical 6-element array. Passes before and
   * after the fix.
   */
  @Test
  void emptyVrfMapsKeepTheSixElementArray() {
    CertState state = CertState.EMPTY.registerPool(POOL_A, 500_000_000L);

    byte[] encoded = state.encode();
    assertEquals(6, topLevelArity(encoded), "no VRF state: the 6-element array");

    CertState restored = CertState.decode(encoded);
    assertArrayEquals(encoded, restored.encode(), "the 6-element codec still round-trips");
    assertEquals(500_000_000L, restored.poolDeposit(POOL_A).orElseThrow());
    assertEquals(Map.of(), restored.poolVrfKeyHashes(), "no VRF tracking of its own");
    assertEquals(Map.of(), restored.poolFutureVrfKeyHashes(), "no future VRF tracking");
  }

  /**
   * (+) a new pool registration records the given deposit and its VRF key as active. Passes before
   * and after the fix.
   */
  @Test
  void newRegistrationRecordsTheGivenDepositAndActiveVrf() {
    CertState registered = CertState.EMPTY.applyCert(poolRegister(VRF_1), 0L, 500_000_000L, 0L);

    assertEquals(500_000_000L, registered.poolDeposit(POOL_A).orElseThrow());
    assertEquals(VRF_1, registered.poolVrfKeyHashes().get(POOL_A));
    assertEquals(Map.of(), registered.poolFutureVrfKeyHashes(), "no future key on first register");
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static Cert.PoolRegister poolRegister(String vrfHex) {
    // Only the pool id and the VRF key hash matter to the fold under test; the rest defaults.
    return new Cert.PoolRegister(HexFormat.of().parseHex(POOL_A), HexFormat.of().parseHex(vrfHex));
  }

  private static long topLevelArity(byte[] encoded) {
    return new CborReader(MemorySegment.ofArray(encoded)).readArrayHeader();
  }

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }
}
