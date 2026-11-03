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
package com.zw3rk.bean.node.forge;

import java.util.Objects;

/**
 * Everything a pre-built forge body depends on that can change between the pre-build and the slot
 * boundary. A cached body is reused only when the key read at the slot equals the key read before
 * the pre-build ran; {@link #firstDifference} names the first component that moved, for the {@code
 * prebuilt=miss(<reason>)} tag and the miss counter.
 *
 * <p>Appends to the mempool are deliberately NOT in the key: a transaction admitted after the
 * pre-build simply rides a later block. A removal, drain, clear or re-judgement is (publication
 * generation, reconciled point, view epoch, sources generation).
 *
 * @param slot the slot the body is built FOR (validity intervals are judged at it)
 * @param tip the hex hash of the tip the body extends
 * @param reconciled the chain point the mempool was last reconciled with (or "none")
 * @param publishGeneration the mempool's re-index generation (bumped by any non-append change)
 * @param viewEpoch the lock-free forge view epoch (odd while a pparams rebuild is owed)
 * @param sourcesGeneration bumped whenever the forge validation sources are republished
 * @param ledgerEpoch the NDC-B22 ledger epoch the forge state reported
 * @param ratifyEntered the NDC-B21 RATIFY entered epoch (governance withholding)
 * @param major the protocol major the body is packed for
 * @param pparams the parameters the held set was judged under (compared by value)
 * @param limits the live block packing limits (compared by value)
 * @param extraBodyBytes the certificate segment budget the packer reserves
 * @param ebRefScriptCap the EB reference-script cap in force at the slot
 * @param reservation the EB reservation view, compared by identity
 * @param benchGeneration the poison bench's mutation counter (0 without a bench): a verdict that
 *     struck or cleared a transaction between the pre-build and the slot changes what is excluded
 */
public record ForgeBodyKey(
    long slot,
    String tip,
    String reconciled,
    long publishGeneration,
    long viewEpoch,
    long sourcesGeneration,
    long ledgerEpoch,
    long ratifyEntered,
    int major,
    Object pparams,
    Object limits,
    long extraBodyBytes,
    long ebRefScriptCap,
    Ident reservation,
    long benchGeneration) {

  /** Reference-equality wrapper: a published immutable view changes identity when it changes. */
  public record Ident(Object ref) {
    @Override
    public boolean equals(Object o) {
      return o instanceof Ident other && other.ref == ref;
    }

    @Override
    public int hashCode() {
      return System.identityHashCode(ref);
    }
  }

  /**
   * The key of an EB-only build (the certifying RB's EB): the RB body's packing limits and its
   * certificate segment budget do not enter that build, so they are dropped. A certificate becoming
   * ready between the pre-build and the slot (it changes {@code extraBodyBytes}) is exactly what
   * makes the slot certify, and must not invalidate the certifying variant.
   */
  public ForgeBodyKey forEbOnly() {
    return new ForgeBodyKey(
        slot,
        tip,
        reconciled,
        publishGeneration,
        viewEpoch,
        sourcesGeneration,
        ledgerEpoch,
        ratifyEntered,
        major,
        pparams,
        null,
        0L,
        ebRefScriptCap,
        reservation,
        benchGeneration);
  }

  /** The name of the first component that differs from {@code now}, or null when equal. */
  public String firstDifference(ForgeBodyKey now) {
    if (slot != now.slot) return "slot";
    if (!Objects.equals(tip, now.tip)) return "tip";
    if (!Objects.equals(reconciled, now.reconciled)) return "reconciled";
    if (publishGeneration != now.publishGeneration) return "mempool";
    if (viewEpoch != now.viewEpoch) return "view-epoch";
    if (sourcesGeneration != now.sourcesGeneration) return "sources";
    if (ledgerEpoch != now.ledgerEpoch || ratifyEntered != now.ratifyEntered) return "epoch";
    if (major != now.major || !Objects.equals(pparams, now.pparams)) return "rules";
    if (!Objects.equals(limits, now.limits)) return "limits";
    if (extraBodyBytes != now.extraBodyBytes) return "cert-bytes";
    if (ebRefScriptCap != now.ebRefScriptCap) return "eb-cap";
    if (!Objects.equals(reservation, now.reservation)) return "reservation";
    if (benchGeneration != now.benchGeneration) return "bench";
    return null;
  }

  /**
   * The speculative key (plan item 3, gate 3), field by field. {@code this} is the key read when
   * the speculative body was built on the parent T; {@code now} is the key read at H's adoption and
   * {@code parentHex} is H's hash. {@link #firstDifference} cannot be used as it is: adopting H
   * bumps {@code publishGeneration} and {@code sourcesGeneration}, and the EB reservation view
   * moves with it. Those three are NOT compared here; the commit gate replaces them (the
   * retainForgeable re-judge against the post-H state, and the atomic reservation).
   *
   * @return the name of the first component that must hold and does not, or null
   */
  public String speculativeFirstDifference(ForgeBodyKey now, String parentHex) {
    if (slot != now.slot) return "slot";
    if (!Objects.equals(now.tip, parentHex)) return "tip";
    if (now.reconciled == null || !now.reconciled.endsWith(":" + parentHex)) return "reconciled";
    if (viewEpoch != now.viewEpoch) return "view-epoch";
    if (ledgerEpoch != now.ledgerEpoch || ratifyEntered != now.ratifyEntered) return "epoch";
    if (major != now.major || !Objects.equals(pparams, now.pparams)) return "rules";
    if (!Objects.equals(limits, now.limits)) return "limits";
    if (extraBodyBytes != now.extraBodyBytes) return "cert-bytes";
    if (ebRefScriptCap != now.ebRefScriptCap) return "eb-cap";
    if (benchGeneration != now.benchGeneration) return "bench";
    return null;
  }
}
