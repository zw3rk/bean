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

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/**
 * Locally computes an epoch's Mithril seed parts (B3, {@code lode/plan/bean-native-mithril.md}
 * §6.6) — the {@code next_aggregate_verification_key} and {@code next_protocol_parameters} values
 * every signed {@link com.zw3rk.bean.diagnostics.mithril.ProtocolMessage} carries. {@link
 * LiveSignerContext} reads these verbatim from the aggregator's newest certificate whenever one
 * exists (the byte-exact source, never recomputed then), but the epoch's <b>first</b> certificate
 * is not sealed until roughly two minutes after the epoch opens — the boundary a purely
 * certificate-reading signer misses almost every time. Both parts here are grounded in state
 * bean's own local view can produce without waiting for that certificate: the recorded round's
 * party set + stakes ({@link SignerAggregatorClient#registeredSigners}) and the epoch's protocol
 * parameters ({@code /epoch-settings}).
 *
 * <h2>Byte-exact against a real mainnet certificate</h2>
 *
 * Every construction here is verified against a captured epoch-652 certificate (2026-08-30, {@code
 * node-app/src/test/resources/mithril/live-652/}): {@code
 * protocolParametersHashHex(1944, 16948, 0.2)} reproduces the certificate's {@code
 * next_protocol_parameters} field byte-for-byte, and {@link #nextAggregateVerificationKeyHex}
 * fed {@code epoch-settings-652.json}'s {@code next_signers} vkeys joined with {@code
 * reg651.json}'s stakes reproduces the certificate's {@code next_aggregate_verification_key} field
 * byte-for-byte.
 */
final class MithrilSeedParts {

  private MithrilSeedParts() {}

  /**
   * Upstream {@code ProtocolParameters::compute_hash} ({@code mithril-common}
   * {@code entities/protocol_parameters.rs}) — the value the seed builder injects as {@code
   * next_protocol_parameters}: {@code hex(SHA-256(k_be64 ‖ m_be64 ‖ phi_f_U8F24_be32))}, where
   * {@code U8F24} is the 8.24 fixed-point encoding of {@code phi_f} ({@code round(phi_f · 2^24)} as
   * a big-endian {@code u32}).
   */
  static String protocolParametersHashHex(long k, long m, double phiF) {
    int fixedPhiF = (int) Math.round(phiF * (1L << 24));
    MessageDigest md = sha256();
    md.update(beU64(k));
    md.update(beU64(m));
    md.update(beU32(fixedPhiF));
    return HexFormat.of().formatHex(md.digest());
  }

  /**
   * The wire {@code next_aggregate_verification_key}: {@code hex(ASCII({"mt_commitment":{"root":
   * [..32..],"nr_leaves":N,"hasher":null},"total_stake":S}))} — the exact inverse of what {@link
   * com.zw3rk.bean.diagnostics.mithril.MithrilStmVerifier} parses an AVK from (which ignores
   * the trailing {@code hasher} field; a real certificate's wire bytes include it, so a byte-exact
   * encoder must too — confirmed against a captured epoch-652 certificate's {@code
   * next_aggregate_verification_key}). {@code parties} must be the epoch's full registered set (any
   * order in; {@link MithrilAvk#build} sorts canonically).
   */
  static String nextAggregateVerificationKeyHex(List<MithrilAvk.Party> parties) {
    MithrilAvk.Avk avk = MithrilAvk.build(parties);
    String json =
        "{\"mt_commitment\":{\"root\":"
            + MithrilSignerWire.byteArrayJson(avk.root())
            + ",\"nr_leaves\":"
            + avk.nrLeaves()
            + ",\"hasher\":null},\"total_stake\":"
            + avk.totalStake()
            + "}";
    return MithrilSignerWire.hexOfJson(json);
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  private static byte[] beU64(long v) {
    byte[] b = new byte[8];
    for (int i = 0; i < 8; i++) {
      b[7 - i] = (byte) (v >>> (8 * i));
    }
    return b;
  }

  private static byte[] beU32(int v) {
    return new byte[] {(byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v};
  }
}
