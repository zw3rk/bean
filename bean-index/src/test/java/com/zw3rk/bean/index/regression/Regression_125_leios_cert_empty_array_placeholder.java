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
package com.zw3rk.bean.index.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.ingest.CardanoBlockDecodeTestAccess;
import com.zw3rk.bean.index.leios.OnChainLeiosIndex;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression for the follow-up bug that the #125 fix surfaced in bean-index's <b>independent</b>
 * block decoder.
 *
 * <p>Per {@code dijkstra.cddl} (cardano-ledger @ {@code leios-prototype}) the two trailing cert
 * segments are {@code leios_cert / nil} and {@code peras_cert / nil}, where the <em>no-cert</em>
 * placeholder is {@code leios_cert = []} (resp. {@code peras_cert = []}) — an <b>empty CBOR
 * array</b> ({@code 0x80}). On the live magic-164 chain a large fraction of ranking blocks carry
 * {@code leios_cert = []} (the rest carry {@code nil}); {@code peras_cert} is always {@code nil}.
 *
 * <p>bean-index's {@code CardanoBlockDecode.strictMaybe} originally treated only CBOR {@code null}
 * ({@code 0xf6}) as "no cert", so the {@code []} placeholder ({@code 0x80}) read as a
 * <b>present</b> certificate — over-reporting {@code leios_cert} presence and inflating {@link
 * OnChainLeiosIndex}'s certifying-RB counts. This mirrors the exact over-report #125 fixed in
 * {@code consensus}'s {@code DijkstraBlock.strictMaybe} ({@code a987211c3}: both {@code []} and
 * {@code nil} ⇒ absent).
 *
 * <p>Red before the fix: a Dijkstra RB with {@code leios_cert = []} decodes to a <em>present</em>
 * cert and is counted as a certifying RB (count 1). Green after: {@code []} classifies as absent,
 * so the cert is empty and no certifying RB is recorded (count 0). Analytics-only — this never
 * affected block-serving/interop (that was #125, in {@code consensus}).
 */
final class Regression_125_leios_cert_empty_array_placeholder {

  private static final byte[] EMPTY_CBOR_ARRAY = {(byte) 0x80}; // leios_cert = [] placeholder
  private static final byte[] CBOR_NULL = {(byte) 0xf6}; // the / nil arm

  private final byte[] addr = Fixtures.baseAddress(0x01, 0x02);

  /**
   * A no-transaction Dijkstra RB whose {@code leios_cert} is the {@code []} empty-array placeholder
   * and whose {@code peras_cert} is {@code nil} — the exact shape of the golden {@code rb-81117}
   * and of the large fraction of live magic-164 RBs that carry no Leios certificate.
   */
  @Test
  void emptyArrayLeiosCertIsAbsentNotAPresentCert() {
    BlockView view =
        Fixtures.dijkstraView(
            100,
            1,
            0xA1,
            Fixtures.emptyConwaySegments(),
            EMPTY_CBOR_ARRAY, // leios_cert = [] (the no-cert placeholder)
            CBOR_NULL); // peras_cert = nil
    IngestBlock block =
        CardanoBlockDecodeTestAccess.decode(view, new IndexPoint(100, Fixtures.hash32(0xA1)), 1)
            .orElseThrow();

    // The Leios carrier is present (this is a Dijkstra block), but leios_cert = [] means NO cert.
    IngestBlock.RbLeios leios = block.leios().orElseThrow();
    assertTrue(
        leios.leiosCert().isEmpty(),
        "leios_cert = [] (0x80) is the no-cert placeholder ⇒ absent, not a present cert");
    assertTrue(leios.perasCert().isEmpty(), "peras_cert = nil ⇒ absent");

    // The over-report surfaced here: the on-chain Leios index must NOT count a []-placeholder block
    // as a certifying RB.
    OnChainLeiosIndex idx = new OnChainLeiosIndex();
    idx.apply(block);
    assertEquals(
        0,
        idx.certifyingRbCount(),
        "a leios_cert = [] block carries no certificate ⇒ 0 certifying RBs");
  }

  /** {@code peras_cert = []} is likewise the no-cert placeholder — both segments share the fix. */
  @Test
  void emptyArrayPerasCertIsAbsent() {
    BlockView view =
        Fixtures.dijkstraView(
            100, 1, 0xA1, Fixtures.emptyConwaySegments(), CBOR_NULL, EMPTY_CBOR_ARRAY);
    IngestBlock block =
        CardanoBlockDecodeTestAccess.decode(view, new IndexPoint(100, Fixtures.hash32(0xA1)), 1)
            .orElseThrow();
    assertTrue(block.leios().orElseThrow().perasCert().isEmpty(), "peras_cert = [] ⇒ absent");
  }

  /** A genuine (populated) cert is still reported present — the fix must not swallow real certs. */
  @Test
  void populatedLeiosCertIsStillPresent() {
    byte[] realCert = {(byte) 0x82, 0x01, 0x02}; // a non-empty structure — a real cert payload
    BlockView view =
        Fixtures.dijkstraView(100, 1, 0xA1, Fixtures.emptyConwaySegments(), realCert, CBOR_NULL);
    IngestBlock block =
        CardanoBlockDecodeTestAccess.decode(view, new IndexPoint(100, Fixtures.hash32(0xA1)), 1)
            .orElseThrow();
    Optional<byte[]> cert = block.leios().orElseThrow().leiosCert();
    assertTrue(cert.isPresent(), "a populated leios_cert is a real, present certificate");

    OnChainLeiosIndex idx = new OnChainLeiosIndex();
    idx.apply(block);
    assertEquals(1, idx.certifyingRbCount(), "a real leios_cert IS a certifying RB");
  }
}
