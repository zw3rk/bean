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

import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.testkit.RejectCorpus;
import org.junit.jupiter.api.Test;

/**
 * Header-validation reject corpus (HE-D / HE-D2). Every vector is a header bean's Praos validation
 * must reject; {@link HeaderValidator#verify} returns {@code false} for each. Run by {@code make
 * verify-rejects}; gates the header enforce-flip (HE-A5).
 *
 * <p>HE-D1 seeds the structural-rejection vectors (malformed headers), which are self-contained.
 * HE-D2 adds the cryptographic-rejection vectors (mutated KES signature, wrong VRF proof,
 * replayed/skipped opcert counter, out-of-window KES period, σ-too-low leader) — those forge a
 * valid header first and then corrupt one field, so they live alongside the {@code forge(...)}
 * fixture in {@link HeaderValidatorTest}.
 */
final class HeaderRejectCorpusTest {

  // verify() rejects a malformed header at decode, before any of these inputs are consulted, so
  // their exact values are irrelevant for the structural vectors below.
  private static final long SLOTS_PER_KES_PERIOD = 129_600L;

  // "Rejected" = NOT accepted = verify returns false OR fails to decode (throws). A header that
  // cannot even be decoded is rejected, not accepted; the follow loop's monitor likewise treats a
  // decode failure as "not validated" rather than a crash, so collapsing throw -> false here models
  // the real reject semantics. (HeaderValidator.verify is not uniformly total on malformed input —
  // truncated CBOR throws CborUnderflowException; that is still a rejection.)
  private static boolean accepts(byte[] header) {
    try {
      return HeaderValidator.verify(
          header, new byte[32], Ratio.of(1, 1), Ratio.ONE, SLOTS_PER_KES_PERIOD);
    } catch (RuntimeException decodeFailure) {
      return false;
    }
  }

  @Test
  void rejectsStructurallyMalformedHeaders() {
    RejectCorpus.expectReject("header/empty", () -> accepts(new byte[0]));
    RejectCorpus.expectReject(
        "header/garbage", () -> accepts(new byte[] {(byte) 0xff, (byte) 0xff, 0x01, 0x02}));
    // 0x82 = CBOR "array(2)" header with no contents — a truncated [header_body, kes_sig] frame.
    RejectCorpus.expectReject("header/truncated-array", () -> accepts(new byte[] {(byte) 0x82}));
    // A well-formed CBOR scalar that is not a Conway header structure.
    RejectCorpus.expectReject(
        "header/not-a-header", () -> accepts(new byte[] {0x00, 0x01, 0x02, 0x03, 0x04}));
  }
}
