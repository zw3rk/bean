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
package com.zw3rk.bean.node.pq;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.PqHeaderValidator;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.PqHeaderCodec;
import com.zw3rk.bean.node.PeerHeaderValidator;
import java.lang.foreign.MemorySegment;

/**
 * The PQ header-validation pipeline seam: decode a raw header with {@link PqHeaderCodec} and
 * judge it with {@link PqHeaderValidator} under the boot-installed {@link PqNodeGate} config,
 * with ancestor OpCert lookup served by a {@link PqOpCertTracker}.
 *
 * <p>{@link PqHeaderCrypto} adapts it to {@link PeerHeaderValidator.HeaderCrypto} so the
 * enforce-mode per-peer header validator runs the PQ chain only while the gate is enabled; the
 * classical {@code HeaderValidator} wiring is untouched when it is not. The KES signature is
 * judged over the exact transmitted body bytes ({@code header.bodyBytes()}).
 */
public final class PqHeaderPipeline {

  private PqHeaderPipeline() {}

  /** The validation context a header is judged under (the live Praos constants + local state). */
  public record Context(
      byte[] epochNonce,
      long slotsPerKesPeriod,
      int maxKesEvolutions,
      Ratio sigma,
      Ratio activeSlotCoeff,
      byte[] registeredVrfKeyHash,
      PqOpCertTracker tracker) {}

  /** Decode {@code rawHeader} and judge it; a decode failure is a {@code MALFORMED} refusal. */
  public static PqHeaderValidator.Result check(byte[] rawHeader, Context ctx, PqConfig config) {
    PqHeaderCodec.Header header;
    try {
      header = PqHeaderCodec.read(new CborReader(MemorySegment.ofArray(rawHeader)));
    } catch (RuntimeException malformed) {
      return new PqHeaderValidator.Result(
          java.util.Optional.of(PqHeaderValidator.Refusal.MALFORMED),
          "PQ header decode failed: " + malformed.getMessage(),
          false);
    }
    return check(header, ctx, config);
  }

  /** Judge an already-decoded PQ header. */
  public static PqHeaderValidator.Result check(
      PqHeaderCodec.Header header, Context ctx, PqConfig config) {
    PqHeaderValidator.Input in =
        new PqHeaderValidator.Input(
            header.slot(),
            header.issuerVkey(),
            header.hotVkey(),
            header.counter(),
            header.kesPeriod(),
            header.ocertSigma(),
            header.kesSignature(),
            header.bodyBytes(),
            header.vrfVkey(),
            header.vrfOutput(),
            header.vrfProof(),
            ctx.epochNonce(),
            ctx.slotsPerKesPeriod(),
            ctx.maxKesEvolutions(),
            ctx.sigma(),
            ctx.activeSlotCoeff(),
            ctx.registeredVrfKeyHash(),
            header.compact(),
            header.coldVkey(),
            ctx.tracker());
    PqHeaderValidator.Result result = PqHeaderValidator.check(in, config);
    if (result.accepted() && result.reuseIntroduced()) {
      ctx.tracker()
          .noteIntroduced(
              header.poolKeyHash(),
              header.hotVkey(),
              header.counter(),
              header.kesPeriod(),
              header.slot());
    }
    return result;
  }

  /**
   * {@link PeerHeaderValidator.HeaderCrypto} over {@link PqHeaderPipeline}: wired into {@code
   * PeerHeaderValidator.forSnapshot} only while {@link PqNodeGate#enabled()}. When leadership is
   * not being judged ({@code checkLeadership == false}) the coefficient is raised to 1 so the
   * crypto chain runs without the leader-value verdict, mirroring the classical chain's posture.
   */
  public record PqHeaderCrypto(
      long slotsPerKesPeriod, int maxKesEvolutions, Ratio activeSlotCoeff, PqOpCertTracker tracker)
      implements PeerHeaderValidator.HeaderCrypto {

    @Override
    public boolean verify(
        byte[] rawHeader,
        byte[] epochNonce,
        Ratio sigma,
        boolean checkLeadership,
        byte[] registeredVrfKeyHash) {
      if (!PqNodeGate.enabled()) {
        return false; // the classical chain owns a disabled network; never consulted there
      }
      Ratio f = checkLeadership ? activeSlotCoeff : Ratio.ONE;
      Context ctx =
          new Context(
              epochNonce, slotsPerKesPeriod, maxKesEvolutions, sigma, f, registeredVrfKeyHash, tracker);
      return check(rawHeader, ctx, PqNodeGate.config()).accepted();
    }
  }
}
