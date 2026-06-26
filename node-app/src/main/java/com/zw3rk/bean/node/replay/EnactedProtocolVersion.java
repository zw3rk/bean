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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.node.EpochSchedule;
import java.util.List;

/**
 * The <b>enacted</b> protocol-major version per Conway epoch, vendored per network from koios
 * {@code epoch_params._epoch_no=N .protocol_major} (which reports the <em>enacted</em> major per
 * epoch) — the from-genesis phase-2 soak's correct protocol-version source (ADR-0027 G4 / the V3
 * variant-C fix).
 *
 * <p><b>Why this exists — the header PV ≠ the enacted PV in the HF window.</b> {@link
 * Phase2GenesisSoak#observeChunk} originally sourced each Conway block's protocol major from the
 * block <b>header</b> ({@code header_body}'s {@code protocol_version = [major, minor]}). But a
 * block-producer <em>advertises</em> a protocol-version upgrade in its header <b>before</b>
 * consensus enacts it: across a hard-fork window the header major runs <em>ahead</em> of the
 * enacted major (e.g. on preprod a header advertising {@code 10} was validated by the node under
 * enacted {@code 9}; around the e294 vanRossem boundary a header may advertise {@code 11} while the
 * enacted major is still {@code 10}). The ledger costs scripts (and sizes the PV9 stake deposit)
 * against the <b>enacted</b> version, so the soak must too — otherwise a pre-vanRossem V3 division
 * script in the HF window is costed under variant E (the header's advertised {@code 11}) instead of
 * the deployed variant C (the enacted {@code 10}), reproducing the V3 budget over-count the C/E
 * split fixes.
 *
 * <p><b>The enacted-PV schedule (preprod — koios ground truth).</b> Verified against koios {@code
 * epoch_params}: {@code protocol_major} is {@code 9} for epochs 163–180, {@code 10} for 181–293,
 * {@code 11} for 294+ (epochs ≤162 are Babbage, {@code 8}). NOTE these PV boundaries (e181, e294)
 * do NOT align with the {@code cost_models} RLE change points the {@link EpochCostModelTable} keys
 * on (e180, e289) — so the enacted PV genuinely needs its own per-epoch boundaries, not the
 * cost-model table's segments.
 *
 * <p><b>Immutable + thread-confined.</b> The boundaries are network constants; {@link #forSlot} /
 * {@link #forEpoch} are pure lookups, safe to share across the soak's worker threads.
 */
public final class EnactedProtocolVersion {

  /** One enacted-PV step: the protocol major in force from {@code fromEpoch} (inclusive) onward. */
  private record Boundary(long fromEpoch, int protocolMajor) {}

  private final EpochSchedule epochs;

  /** The enacted-PV boundaries, ascending by {@code fromEpoch}. */
  private final List<Boundary> boundaries;

  private EnactedProtocolVersion(EpochSchedule epochs, List<Boundary> boundaries) {
    this.epochs = epochs;
    this.boundaries = List.copyOf(boundaries);
  }

  /**
   * The vendored enacted-PV schedule for {@code network}, or {@code null} when none is vendored for
   * it. Today only {@code preprod} (the from-genesis soak network) is vendored; other networks
   * return {@code null} so the soak falls back to the block-header PV.
   *
   * <p>preprod (koios-verified): Conway PV9 from e163, PV10 from e181, PV11 from e294. Epochs
   * before e163 are Babbage (PV8) — no Conway script can appear there, so the first boundary is PV8
   * to keep the lookup total (any pre-Conway slot maps to it).
   */
  public static EnactedProtocolVersion forNetwork(String network) {
    if (!"preprod".equals(network)) {
      return null;
    }
    return new EnactedProtocolVersion(
        EpochSchedule.forNetwork("preprod"),
        List.of(
            new Boundary(0, 8), // pre-Conway (Byron→Babbage) — PV8; keeps the lookup total
            new Boundary(163, 9), // Chang HF enacted (Conway, PV9): epochs 163–180
            new Boundary(181, 10), // intra-Conway PV10: epochs 181–293
            new Boundary(294, 11))); // vanRossem HF enacted (PV11): epochs 294+
  }

  /** The enacted protocol major in force at the epoch the absolute {@code slot} falls in. */
  public int forSlot(long slot) {
    return forEpoch(epochs.epochOf(slot));
  }

  /**
   * The enacted protocol major in force at {@code epoch} (the last boundary whose start ≤ epoch).
   */
  public int forEpoch(long epoch) {
    int major = boundaries.getFirst().protocolMajor();
    for (Boundary b : boundaries) {
      if (b.fromEpoch() <= epoch) {
        major =
            b.protocolMajor(); // boundaries are ascending; keep the last whose fromEpoch ≤ epoch
      } else {
        break;
      }
    }
    return major;
  }
}
