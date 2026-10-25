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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * The cryptographic verification of a <b>TPraos</b> header's authorship (genesis-sync plan M8.2) —
 * the operational cert + KES signature, the same chain of trust bean's Praos {@link
 * HeaderValidator} applies, adapted to the 15-field TPraos {@code header_body}:
 *
 * <ol>
 *   <li><b>opcert</b> — the issuer's cold key signed the operational cert (binding the hot KES
 *       key),
 *   <li><b>KES</b> — the hot KES key signed the {@code header_body} bytes, at the period implied by
 *       the block's slot and the cert's start period (and that period is within the cert window).
 * </ol>
 *
 * <p>The mechanism is identical to Praos (it shares {@link OperationalCert} + {@link Sum6Kes});
 * only the field positions differ — the opcert is inlined into the TPraos {@code header_body}
 * rather than nested. The two-VRF leadership (the stake lottery / overlay) is a separate concern
 * ({@link OperationalCert} authorship is verified here; leadership in {@code OverlayLeadership} +
 * the VRF). Verified against a real Preview Alonzo header.
 */
public final class TPraosHeaderVerify {

  private TPraosHeaderVerify() {}

  /**
   * Verify the operational cert + KES signature of a TPraos header. {@code slotsPerKesPeriod} and
   * {@code maxKesEvolutions} come from shelley-genesis.
   *
   * @return true iff the opcert is cold-key-signed, its period is in window, and the KES signature
   *     over the header_body verifies at the implied period.
   */
  public static boolean verifyKesAndOpcert(
      byte[] header, long slotsPerKesPeriod, int maxKesEvolutions) {
    if (header == null || slotsPerKesPeriod <= 0 || maxKesEvolutions <= 0) {
      return false;
    }
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(header));
      r.readArrayHeader(); // [header_body, kes_signature]
      byte[] headerBody = r.readRawItem().toArray(ValueLayout.JAVA_BYTE); // the KES-signed message
      byte[] kesSignature = CborSegments.bytes(r.readByteString());

      TPraosHeader h = TPraosHeader.decode(header);
      OperationalCert ocert =
          new OperationalCert(h.ocertHotVkey(), h.ocertN(), h.ocertKesPeriod(), h.ocertSigma());
      if (!ocert.verify(h.issuerVkey())) {
        return false; // the cold key did not authorise this hot KES key
      }
      long blockKesPeriod = Math.floorDiv(h.slot(), slotsPerKesPeriod);
      if (!ocert.withinWindow(blockKesPeriod, Math.min(maxKesEvolutions, Sum6Kes.PERIODS))) {
        return false; // block's KES period outside the cert's evolution window
      }
      int keyPeriod = Math.toIntExact(blockKesPeriod - h.ocertKesPeriod());
      return Sum6Kes.verify(h.ocertHotVkey(), keyPeriod, headerBody, kesSignature);
    } catch (RuntimeException malformed) {
      return false; // malformed bytes are not a verdict — fail closed, never throw
    }
  }
}
