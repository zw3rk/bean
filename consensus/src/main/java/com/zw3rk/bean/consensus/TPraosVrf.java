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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Vrf;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Optional;

/**
 * TPraos (Shelley→Alonzo) block-header VRF verification — the pre-Praos counterpart of {@link
 * LeaderElection}. A TPraos header carries <b>two</b> VRF certificates (Praos collapsed them into
 * one): a <em>nonce</em> VRF (whose output feeds the epoch-nonce evolution) and a <em>leader</em>
 * VRF (whose output decides slot leadership), each evaluated over a distinct seed.
 *
 * <p>The seed (cardano-protocol-tpraos {@code Cardano.Protocol.TPraos.BHeader.mkSeed}):
 *
 * <pre>
 *   mkSeed uc slot eNonce = xor( Blake2b256( word64BE(slot) ‖ eNonceBytes ), ucBytes )
 * </pre>
 *
 * where {@code uc} is the per-VRF "universal constant" nonce — {@code seedEta = mkNonceFromNumber
 * 0} for the nonce VRF and {@code seedL = mkNonceFromNumber 1} for the leader VRF, and {@code
 * mkNonceFromNumber n = Blake2b256(word64BE(n))} (cardano-ledger {@code BaseTypes}). A neutral
 * {@code eNonce} omits its bytes; a neutral {@code uc} skips the xor (never the case here — both
 * seeds are 32-byte hashes). The VRF is the same ietf draft-03 ECVRF as Praos ({@link Vrf}).
 *
 * <p><b>Initial nonce η₀.</b> For a from-genesis verification the epoch nonce of the first epoch is
 * the chain's initial nonce, which ouroboros-consensus derives ({@code
 * Cardano.Tools.DBAnalyser.Block.Cardano}) as {@code Nonce (hashWith id content)} — the Blake2b-256
 * of the <em>raw shelley-genesis file bytes</em> (not its CBOR; exact bytes, formatting included).
 * See {@link #initialNonce(byte[])}.
 *
 * <p>Verified against the real Preview epoch-0 Alonzo block (slot 0): both VRFs check out with η₀ =
 * {@code Blake2b256(shelley-genesis.json)}. See {@code TPraosVrfTest}.
 */
public final class TPraosVrf {

  private TPraosVrf() {}

  /**
   * {@code seedEta = mkNonceFromNumber 0} = {@code Blake2b256(word64BE(0))} (nonce-VRF constant).
   */
  private static final byte[] SEED_ETA = Blake2b.hash256(word64be(0));

  /**
   * {@code seedL = mkNonceFromNumber 1} = {@code Blake2b256(word64BE(1))} (leader-VRF constant).
   */
  private static final byte[] SEED_L = Blake2b.hash256(word64be(1));

  /**
   * The chain's initial nonce η₀ = {@code Blake2b256(rawShelleyGenesisFileBytes)} — the epoch nonce
   * seeding the first epoch (ouroboros-consensus {@code Nonce (hashWith id content)}). The hash is
   * over the exact on-disk genesis bytes; a reformatted/re-serialized copy yields a different η₀.
   */
  public static byte[] initialNonce(byte[] rawShelleyGenesisFileBytes) {
    return Blake2b.hash256(rawShelleyGenesisFileBytes);
  }

  /**
   * The TPraos VRF seed: {@code xor( Blake2b256(word64BE(slot) ‖ epochNonce), ucNonce )}. {@code
   * epochNonce} is the raw 32-byte nonce value, or an empty array for the neutral nonce (its bytes
   * are then omitted from the hash input). {@code ucNonce} is {@link #SEED_ETA} or {@link #SEED_L}.
   */
  static byte[] mkSeed(byte[] ucNonce, long slot, byte[] epochNonce) {
    byte[] input = epochNonce.length == 0 ? word64be(slot) : concat(word64be(slot), epochNonce);
    byte[] inner = Blake2b.hash256(input);
    byte[] seed = inner.clone();
    for (int i = 0; i < seed.length; i++) {
      seed[i] ^= ucNonce[i];
    }
    return seed;
  }

  /**
   * Verify a TPraos header's nonce and leader VRF certificates against {@code epochNonce} (the raw
   * nonce value, empty for neutral). Returns the raw 64-byte leader VRF <em>output</em> when
   * <b>both</b> certificates verify and match the header's carried outputs; {@link
   * Optional#empty()} otherwise.
   *
   * <p>HC60: in the TPraos eras that output IS the leader value: read as a big-endian natural over
   * {@code certNatMax = 2^512} ({@code checkLeaderValue}, cardano-ledger a8202cd7f3
   * libs/cardano-protocol/src/Cardano/Protocol/TPraos/BlockHeader.hs:337-348). It is NOT {@link
   * LeaderElection#leaderValue}, which is the Babbage+ Praos recipe ({@code Blake2b256("L" ‖
   * output)} over {@code 2^256}); feeding this output to that recipe judges a TPraos leader against
   * the wrong lottery.
   */
  public static Optional<byte[]> verify(TPraosHeader header, byte[] epochNonce) {
    byte[] vrfVkey = header.vrfVkey();

    byte[] nonceSeed = mkSeed(SEED_ETA, header.slot(), epochNonce);
    Optional<byte[]> nonceOut = Vrf.verify(vrfVkey, nonceSeed, header.nonceVrf().proof());
    if (nonceOut.isEmpty() || !Arrays.equals(nonceOut.get(), header.nonceVrf().output())) {
      return Optional.empty();
    }

    byte[] leaderSeed = mkSeed(SEED_L, header.slot(), epochNonce);
    Optional<byte[]> leaderOut = Vrf.verify(vrfVkey, leaderSeed, header.leaderVrf().proof());
    if (leaderOut.isEmpty() || !Arrays.equals(leaderOut.get(), header.leaderVrf().output())) {
      return Optional.empty();
    }
    return leaderOut;
  }

  private static byte[] word64be(long v) {
    return ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(v).array();
  }

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] out = new byte[a.length + b.length];
    System.arraycopy(a, 0, out, 0, a.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }
}
