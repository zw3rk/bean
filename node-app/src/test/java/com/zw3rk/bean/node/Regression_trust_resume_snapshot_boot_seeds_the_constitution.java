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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.Point;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * TRUST-constitution (alpha.3): a snapshot-booted monitor seeds the enacted constitution — the
 * verbatim anchor plus the guardrails hash — so its first export already carries the trailing
 * constitution field and a TRUST resume restores the fresh-fold value instead of {@code unknown}.
 *
 * <p>Red without the boot-side fix: there is no boot path that sets the anchor, so {@code
 * exportPulserSidecar} omits the constitution even with the hash known, and the resume wipes the
 * guardrails to null. A hash-only boot still exports nothing (never a guessed anchor) and resumes
 * {@code unknown}.
 */
final class Regression_trust_resume_snapshot_boot_seeds_the_constitution {

  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final long E = 5;

  /** The enacted constitution's guardrails script hash (a 28-byte script hash). */
  private static final byte[] H = filled(28, 0xC3);

  @Test
  void snapshotBootSeedsTheConstitutionIntoTheFirstExport() {
    Point point = Point.at(EPOCHS.firstSlotOf(E) + 40, filled(32, 9));
    byte[] anchor = anchorBytes("https://constitution.example/snapshot", filled(32, 0xA6));

    RatifyMonitor booted = monitor();
    booted.bootGuardrails(Optional.of(H.clone()), anchor.clone());
    booted.seedEmptyEraEntryPulser(E, pparams(), GovRelation.ROOT);
    byte[] exported =
        booted.exportPulserSidecar(point).orElseThrow(() -> new AssertionError("a freeze exists"));
    PulserFreezeSidecarCodec.Decoded decoded = PulserFreezeSidecarCodec.decode(exported);
    assertNotNull(decoded, "the export is a decodable sidecar");
    assertArrayEquals(
        anchor, decoded.knownConstitution().orElseThrow().anchor(), "verbatim anchor");
    assertArrayEquals(
        H,
        decoded.knownConstitution().orElseThrow().guardrailsHash().orElseThrow(),
        "guardrails hash");

    RatifyMonitor resumed = monitor();
    assertTrue(resumed.installPulserSidecar(point, exported), "the TRUST resume installs it");
    assertArrayEquals(
        H,
        resumed.enactedChain().guardrails().script().orElseThrow(),
        "the resume restores the fresh-fold value");
  }

  @Test
  void hashOnlyBootExportsNoConstitutionAndResumesUnknown() {
    Point point = Point.at(EPOCHS.firstSlotOf(E) + 40, filled(32, 9));

    RatifyMonitor booted = monitor();
    booted.bootGuardrails(Optional.of(H.clone()));
    booted.seedEmptyEraEntryPulser(E, pparams(), GovRelation.ROOT);
    byte[] exported =
        booted.exportPulserSidecar(point).orElseThrow(() -> new AssertionError("a freeze exists"));
    assertTrue(
        PulserFreezeSidecarCodec.decode(exported).knownConstitution().isEmpty(),
        "a hash with no anchor is never exported as a guess");

    RatifyMonitor resumed = monitor();
    assertTrue(resumed.installPulserSidecar(point, exported), "the TRUST resume installs it");
    assertNull(resumed.enactedChain().guardrails(), "unknown, never guessed");
  }

  private static RatifyMonitor monitor() {
    return RatifyMonitor.pointAware(
        EPOCHS,
        1L,
        GovRelation.ROOT,
        () -> GovState.EMPTY,
        () -> VoteDelegationState.EMPTY,
        cred -> 0L,
        Map::of,
        Regression_trust_resume_snapshot_boot_seeds_the_constitution::pparams,
        epoch ->
            new Inputs(
                new DRepStakeDistribution(Map.of()),
                cred -> false,
                List.of(),
                0L,
                new CommitteeState(
                    List.of(new CommitteeMember(Optional.empty(), true)),
                    Ratio.of(1, 2),
                    true,
                    true),
                id -> 1_000_000L,
                GovernanceEnactment.UNBOUNDED_TREASURY),
        (epoch, pp) -> {},
        (p, o) -> {});
  }

  /** Upstream's {@code Anchor = [url, dataHash]}, kept verbatim (never parsed). */
  private static byte[] anchorBytes(String url, byte[] dataHash) {
    return new CborWriter().writeArrayHeader(2).writeText(url).writeBytes(dataHash).toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] pparams() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(10).writeUInt(0);
      } else if (i == 22) {
        w.writeArrayHeader(5);
        for (int k = 0; k < 5; k++) {
          unit(w);
        }
      } else if (i == 23) {
        w.writeArrayHeader(10);
        for (int k = 0; k < 10; k++) {
          unit(w);
        }
      } else {
        w.writeUInt(0);
      }
    }
    return w.toByteArray();
  }

  private static void unit(CborWriter w) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
  }
}
