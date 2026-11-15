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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * The behavioural spec (positive + negative) for the {@link StrictMapDuplicateKeyCheck} monitor
 * (review workstream B3 / CBOR-03 — strict map grammar, duplicate keys). The negative vectors are
 * the <b>red</b>: a Conway <b>multiasset</b> map ({@code policy_id => { asset_name => amount }})
 * that repeats a policy-id or an asset-name key must make the check fire, while the very same body
 * is <b>accepted by the lenient</b> {@link ConwayTx#decodeBody} — the
 * "accept-what-the-node-rejects" divergence the reject-differential harness measures against
 * settled history. The positive vectors pin that a dup-free multiasset (in a mint and in an output
 * value) never fires, so the check can never false-reject a real transaction.
 *
 * <h2>Why the multiasset map — and only it — is the sound target</h2>
 *
 * The node decodes every multiasset with cardano-ledger's {@code decodeMultiAssetMaps = decodeMap
 * decCBOR (decodeMap decCBOR decodeAmount)} ({@code Cardano.Ledger.Mary.Value}). {@code decodeMap}
 * → {@code decodeMapByKey} selects {@code decodeMapEnforceNoDuplicates} at <b>decoder version ≥
 * 9</b> ({@code Cardano.Ledger.Binary.Decoding.Decoder}), which {@code fail}s with "Duplicate key
 * detected in the Map" on a repeated key. Conway's {@code ProtVerLow = 9} ({@code
 * Cardano.Ledger.Conway.Era}), and the decoder version equals the protocol major, so <b>Conway
 * rejects</b> a duplicate policy-id or asset-name key — pinned upstream by {@code
 * prop_shouldFailMapWithDupKeys} ("map duplicates are not allowed starting v9", cardano-ledger
 * {@code Test.Cardano.Ledger.Binary.Failure}). Pre-v9 the same decoder took {@code
 * decodeIsListByKey} → {@code fromListN} = {@code Map.fromList} (last-wins merge), which is exactly
 * what bean's lenient {@link ConwayOutputCodec#decodeMultiAsset} still does ({@code
 * quantities.merge(..., BigInteger::add)}) — so bean <b>merges</b> what Conway rejects. That is the
 * monitor gap.
 *
 * <p>The top-level {@code transaction_body} / {@code witness_set} maps are also dup-rejecting in
 * the node ({@code SparseKeyed}), but bean's lenient decoder <b>already</b> rejects a duplicate
 * there ({@code ConwayCbor.forEachMapEntryNoDuplicateKeys}); both reject, so there is no divergence
 * to monitor and they are out of this check's scope.
 */
final class StrictMapDuplicateKeyCheckTest {

  private static byte[] hex(String h) {
    return HexFormat.of().parseHex(h.replace(" ", ""));
  }

  // A 28-byte policy_id (hash28) and a second, distinct one.
  private static final String P1 = "581c 11111111111111111111111111111111111111111111111111111111";
  private static final String P2 = "581c 22222222222222222222222222222222222222222222222222222222";

  // The common payment prefix: inputs (0), a plain output (1), fee (2). Callers append a mint (9)
  // or replace the output. Top-level int keys are distinct (so the lenient no-dup body walk is
  // satisfied) — every firing is attributable solely to a byte-key multiasset map.
  private static final String INPUTS_OUT_FEE =
      "00 81 82 5820 0000000000000000000000000000000000000000000000000000000000000000 00"
          + "01 81 82 581d60" + "00".repeat(28) + " 1a000dbba0"
          + "02 1a000186a0";

  // A transaction_body a4{0,1,2,9} whose mint (key 9) is the given multiasset map bytes.
  private static byte[] mintBody(String multiasset) {
    return hex("a4" + INPUTS_OUT_FEE + "09" + multiasset);
  }

  // A transaction_body a3{0,1,2} whose single output (key 1) is the given post-alonzo output map.
  private static byte[] outputBody(String outputMap) {
    return hex(
        "a3"
            + "00 81 82 5820 0000000000000000000000000000000000000000000000000000000000000000 00"
            + "01 81"
            + outputMap
            + "02 1a000186a0");
  }

  // ────────────────────────── positive: dup-free multiasset never fires ──────────────────────────

  @Test
  void acceptsADupFreeMint() {
    // One policy, two DISTINCT assets — no duplicate key anywhere. The node accepts; so must we.
    byte[] body = mintBody("a1" + P1 + "a2 4141 01 4142 02");
    assertDoesNotThrow(() -> ConwayTx.decodeBody(body, false));
    assertDoesNotThrow(() -> StrictMapDuplicateKeyCheck.inspect(body));
  }

  @Test
  void acceptsADupFreeMultiPolicyMint() {
    // Two distinct policies, each with one asset — again no repeated key.
    byte[] body = mintBody("a2" + P1 + "a1 4141 01" + P2 + "a1 4141 01");
    assertDoesNotThrow(() -> ConwayTx.decodeBody(body, false));
    assertDoesNotThrow(() -> StrictMapDuplicateKeyCheck.inspect(body));
  }

  @Test
  void acceptsABodyWithoutAMint() {
    // The overwhelmingly common case — a plain payment carries no multiasset at all.
    byte[] body =
        hex(
            "a3"
                + "00 81 82 5820"
                + " 0000000000000000000000000000000000000000000000000000000000000000 00"
                + "01 81 82 581d60" + "00".repeat(28) + " 1a000dbba0"
                + "02 1a000186a0");
    assertDoesNotThrow(() -> StrictMapDuplicateKeyCheck.inspect(body));
  }

  @Test
  void acceptsADupFreeOutputValueMultiasset() {
    // An output whose value is [coin, { P1 => { A => 1, B => 2 } }] — distinct asset keys.
    byte[] body = outputBody("a2 00 581d60" + "00".repeat(28) + " 01 82 1a000f4240 a1" + P1 + "a2 4141 01 4142 02");
    assertDoesNotThrow(() -> ConwayTx.decodeBody(body, false));
    assertDoesNotThrow(() -> StrictMapDuplicateKeyCheck.inspect(body));
  }

  // ────────────────────────── negative: a real duplicate fires (the red)
  // ──────────────────────────

  @Test
  void firesOnADuplicateAssetNameInAMint() {
    // One policy whose inner asset map repeats key 0x41: a2{ "A" => 1, "A" => 2 }. The node's
    // decodeMapEnforceNoDuplicates rejects it in Conway; pre-Conway Map.fromList overwrites it.
    byte[] body = mintBody("a1" + P1 + "a2 4141 01 4141 02");
    assertDoesNotThrow(
        () -> ConwayTx.decodeBody(body, true),
        "the pre-Conway decoder accepts and overwrites the duplicate asset");
    assertThrows(CborException.class, () -> ConwayTx.decodeBody(body, false));
    assertThrows(CborException.class, () -> StrictMapDuplicateKeyCheck.inspect(body));
  }

  @Test
  void firesOnADuplicatePolicyIdInAMint() {
    // The SAME policy_id appears twice in the outer map: a2{ P1 => {..}, P1 => {..} }. The node
    // rejects the duplicate outer key in Conway; pre-Conway Map.fromList overwrites the policy.
    byte[] body = mintBody("a2" + P1 + "a1 4141 01" + P1 + "a1 4142 02");
    assertDoesNotThrow(() -> ConwayTx.decodeBody(body, true));
    assertThrows(CborException.class, () -> ConwayTx.decodeBody(body, false));
    assertThrows(CborException.class, () -> StrictMapDuplicateKeyCheck.inspect(body));
  }

  @Test
  void firesOnADuplicateAssetNameInAnOutputValue() {
    // The multiasset lives in an output's value [coin, { P1 => { "A" => 1, "A" => 2 } }] — the same
    // node-dup-rejecting decoder as the mint, reached via the output-navigation path.
    byte[] body = outputBody("a2 00 581d60" + "00".repeat(28) + " 01 82 1a000f4240 a1" + P1 + "a2 4141 01 4141 02");
    assertDoesNotThrow(() -> ConwayTx.decodeBody(body, true));
    assertThrows(CborException.class, () -> ConwayTx.decodeBody(body, false));
    assertThrows(CborException.class, () -> StrictMapDuplicateKeyCheck.inspect(body));
  }

  @Test
  void firesRegardlessOfDuplicatePosition() {
    // Three assets under one policy, the duplicate in the middle: { A=>1, B=>2, A=>3 }. The check
    // must walk every entry, not just adjacent pairs.
    byte[] body = mintBody("a1" + P1 + "a3 4141 01 4142 02 4141 03");
    assertDoesNotThrow(() -> ConwayTx.decodeBody(body, true));
    assertThrows(CborException.class, () -> ConwayTx.decodeBody(body, false));
    assertThrows(CborException.class, () -> StrictMapDuplicateKeyCheck.inspect(body));
  }
}
