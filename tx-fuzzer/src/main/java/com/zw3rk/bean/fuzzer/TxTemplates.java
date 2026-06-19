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
package com.zw3rk.bean.fuzzer;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;

/**
 * Builders for a <em>valid</em> Conway transaction baseline plus low-level CBOR corruption helpers.
 *
 * <p>The baseline spends a single known input ({@link #INPUT_ID} worth {@link #INPUT_COIN}) into
 * one script-locked output (header {@code 0x10} — no vkey witness needed), so it is accepted by a
 * relaxed mempool (decodes, no witnesses to verify) and, when the fee conserves value and clears
 * the min-fee, by a full-validation mempool whose tip holds that input. Adversarial generators
 * ({@link ConwayTxFuzzer}) perturb these pieces.
 */
final class TxTemplates {
  private TxTemplates() {}

  /**
   * The single spendable input id; a full-validation tip seeds {@code {INPUT_ID#0 -> INPUT_COIN}}.
   */
  static final byte[] INPUT_ID = filled(32, 0x0A);

  static final int INPUT_INDEX = 0;
  static final long INPUT_COIN = 10_000_000L;

  /** A fee that conserves value and clears the min-fee for the baseline (mirrors MempoolTest). */
  static final long GOOD_FEE = 1_000_000L;

  static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A minimal valid standalone Conway tx a relaxed mempool accepts (full too, with {@code
   * GOOD_FEE}).
   */
  static byte[] validBaseline(long fee) {
    return standalone(validBody(fee), emptyWits(), true, null);
  }

  /**
   * The valid transaction body: {@code {0: [INPUT_ID#0], 1: [{0:addr, 1:INPUT_COIN-fee}], 2: fee}}.
   * Inputs are a plain array (the tag-258 set wrapper is optional in Conway).
   */
  static byte[] validBody(long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0) // inputs
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(INPUT_ID)
        .writeUInt(INPUT_INDEX)
        .writeUInt(1) // outputs
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(filled(29, 0x10)) // script-locked addr, network 0
        .writeUInt(1)
        .writeUInt(INPUT_COIN - fee)
        .writeUInt(2) // fee
        .writeUInt(fee)
        .toByteArray();
  }

  /** An empty witness set ({@code {}}) — the baseline needs none (no vkey/script inputs). */
  static byte[] emptyWits() {
    return new CborWriter().writeMapHeader(0).toByteArray();
  }

  /**
   * A witness set carrying a single vkey witness {@code {0: [[vkey, sig]]}} (lengths uncorrected).
   */
  static byte[] vkeyWits(byte[] vkey, byte[] sig) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(sig)
        .toByteArray();
  }

  /** Assemble a standalone tx {@code [body, wits, is_valid, aux/null]}. */
  static byte[] standalone(byte[] body, byte[] wits, boolean valid, byte[] aux) {
    CborWriter w =
        new CborWriter().writeArrayHeader(4).writeEncoded(body).writeEncoded(wits).writeBool(valid);
    if (aux != null) {
      w.writeEncoded(aux);
    } else {
      w.writeNull();
    }
    return w.toByteArray();
  }

  /** Drop the last {@code n} bytes (truncated frame / lying length). */
  static byte[] truncate(byte[] a, int n) {
    return Arrays.copyOf(a, Math.max(0, a.length - n));
  }

  /** Append extra bytes after a value (trailing-garbage probe). */
  static byte[] concat(byte[] a, byte[] b) {
    byte[] out = Arrays.copyOf(a, a.length + b.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }
}
