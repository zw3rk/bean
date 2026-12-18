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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.LeaderElection;
import com.zw3rk.bean.crypto.pq.IogMlDsaSum6Kes;
import com.zw3rk.bean.crypto.pq.PaddedVrf;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.IogPqHeaderCodec;
import com.zw3rk.bean.network.protocols.chainsync.PqHeaderCodec;
import java.io.IOException;

/**
 * PQ block-header forging behind the genesis gate: the node-app counterpart of the classical
 * forge loop for networks whose Shelley genesis enables PQ cryptography. Headers it produces are
 * decodable by {@link PqHeaderCodec} and acceptable to {@code PqHeaderValidator} (via {@link
 * PqHeaderPipeline}).
 *
 * <p>Per forged slot: take the cached LaV proof from {@link PqLeaderSchedule} (never re-prove,
 * never spin on a non-leader slot — forging a slot the pool did not lead refuses), evolve the
 * {@code PqSum6Kes} key forward to the slot's KES period with atomic on-disk persistence, choose
 * the OpCert form from {@link PqOpCertTracker} (full introduction on first use or after a
 * rollback past the introduction; compact empty-auth reuse afterwards, when {@code opcertReuse}
 * is on), KES-sign the canonical header body, and record the introduction.
 */
public final class PqBlockForger {

  /**
   * A forged header: wire bytes, the signed body, and the form choices made. {@code vrfOutput}
   * is the leader-schedule VRF output (the LaV output on Dingo, the classical Praos output on
   * IOG) the self-adoption path carries.
   */
  public record Forged(
      byte[] headerBytes,
      byte[] bodyBytes,
      byte[] kesSignature,
      long slot,
      long kesPeriod,
      boolean compact,
      boolean reuseIntroduced,
      byte[] vrfOutput) {}

  private final PqConfig config;
  private final PqPoolKeys keys;
  private final PqLeaderSchedule schedule;
  private final PqOpCertTracker tracker;
  private final long slotsPerKesPeriod;

  public PqBlockForger(
      PqConfig config,
      PqPoolKeys keys,
      PqLeaderSchedule schedule,
      PqOpCertTracker tracker,
      long slotsPerKesPeriod) {
    if (!PqConfig.active(config)) {
      throw new IllegalArgumentException("PQ forging needs an enabled PqConfig");
    }
    if (schedule == null && !config.isIog()) {
      throw new IllegalArgumentException(
          "Dingo-profile forging needs a leader schedule (IOG forging proves its classical VRF"
              + " inline and takes a null schedule)");
    }
    if (slotsPerKesPeriod <= 0) {
      throw new IllegalArgumentException("slotsPerKesPeriod must be positive");
    }
    this.config = config;
    this.keys = keys;
    this.schedule = schedule;
    this.tracker = tracker;
    this.slotsPerKesPeriod = slotsPerKesPeriod;
  }

  public PqPoolKeys keys() {
    return keys;
  }

  public PqOpCertTracker tracker() {
    return tracker;
  }

  /**
   * Forge the header for {@code slot}. {@code prevHash} may be {@code null}/empty for genesis.
   * The caller supplies the (already-assembled) body size/hash; the body bytes themselves are
   * not this class's concern — only the header is forged here.
   */
  public Forged forge(
      long slot,
      long blockNo,
      byte[] prevHash,
      long bodySize,
      byte[] bodyHash,
      long protocolMajor,
      long protocolMinor,
      byte[] epochNonce)
      throws IOException {
    if (config.isIog()) {
      return forgeIog(slot, blockNo, prevHash, bodySize, bodyHash, protocolMajor, protocolMinor, epochNonce);
    }
    PqLeaderSchedule.Proven proof =
        schedule
            .proofFor(slot, epochNonce)
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "pool does not lead slot "
                            + slot
                            + " (no cached LaV proof) — refusing to forge a non-leader slot"));
    long blockKesPeriod = Math.floorDiv(slot, slotsPerKesPeriod);
    long relativePeriod = blockKesPeriod - keys.ocertKesPeriod();
    if (relativePeriod < 0) {
      throw new IllegalStateException(
          "slot " + slot + " is before the OpCert KES start period " + keys.ocertKesPeriod());
    }
    // Persisted evolution to the slot's period (a no-op within the period).
    keys.evolveKesTo(relativePeriod);

    boolean reuse = config.opCertReuseActive();
    byte[] poolHash = keys.poolId();
    boolean alreadyIntroduced =
        tracker.introduced(poolHash, keys.hotVkey(), keys.ocertCounter(), keys.ocertKesPeriod());
    byte[] issuer;
    byte[] coldVkey = null;
    byte[] ocertSigma = null;
    boolean introduced = false;
    if (reuse) {
      issuer = poolHash;
      if (!alreadyIntroduced) {
        coldVkey = keys.coldVkeyObject();
        ocertSigma = keys.ocertSignatureObject();
        introduced = true;
      }
    } else {
      issuer = keys.coldVkeyObject();
      ocertSigma = keys.ocertSignatureObject();
    }

    PqHeaderCodec.Header header =
        new PqHeaderCodec.Header(
            new byte[0],
            new byte[0],
            blockNo,
            slot,
            prevHash == null ? new byte[0] : prevHash.clone(),
            issuer,
            keys.lavVkeyObject(),
            proof.output(),
            proof.proofObject(),
            bodySize,
            bodyHash.clone(),
            keys.hotVkey(),
            keys.ocertCounter(),
            keys.ocertKesPeriod(),
            ocertSigma,
            coldVkey,
            reuse,
            protocolMajor,
            protocolMinor,
            false,
            false,
            null,
            0,
            null,
            new byte[0]);
    byte[] body = header.canonicalBody();
    byte[] kesSig = keys.kes().signObject(relativePeriod, body);
    byte[] headerBytes =
        new CborWriter().writeArrayHeader(2).writeEncoded(body).writeBytes(kesSig).toByteArray();
    if (introduced) {
      tracker.noteIntroduced(
          poolHash, keys.hotVkey(), keys.ocertCounter(), keys.ocertKesPeriod(), slot);
    }
    return new Forged(
        headerBytes, body, kesSig, slot, blockKesPeriod, reuse, introduced, proof.output());
  }

  /**
   * Whether this pool leads {@code slot} under the IOG profile's classical Praos VRF (the
   * schedule-free counterpart of {@link PqLeaderSchedule#leads}): proves the slot and judges
   * leadership on the output. The forge loop asks this before forging; {@link #forge} itself
   * proves unconditionally, exactly as the Dingo path trusts its schedule.
   */
  public boolean leadsIog(long slot, byte[] epochNonce, Ratio sigma, Ratio activeSlotCoeff) {
    if (!config.isIog()) {
      throw new IllegalStateException("leadsIog is only for IOG-profile forging");
    }
    PaddedVrf.Result result =
        PaddedVrf.prove(
            keys.classicalVrfSecret(),
            LeaderElection.vrfInput(slot, epochNonce),
            config.vrfPaddingBytes());
    return LeaderElection.isLeader(
        LeaderElection.leaderValue(result.output()), sigma, activeSlotCoeff);
  }

  /**
   * Forge one IOG-profile header: classical Praos VRF proof padded per the config, the
   * issuer-hash + optional-cold-auth {@code HeaderOCert} form (introduction when the tracker
   * has not seen this certificate on the branch, reuse afterwards), and a raw {@code
   * HashedCompactSum6KES(ML-DSA-44)} signature over the canonical body.
   */
  public Forged forgeIog(
      long slot,
      long blockNo,
      byte[] prevHash,
      long bodySize,
      byte[] bodyHash,
      long protocolMajor,
      long protocolMinor,
      byte[] epochNonce)
      throws IOException {
    long blockKesPeriod = Math.floorDiv(slot, slotsPerKesPeriod);
    long relativePeriod = blockKesPeriod - keys.ocertKesPeriod();
    if (relativePeriod < 0) {
      throw new IllegalStateException(
          "slot " + slot + " is before the OpCert KES start period " + keys.ocertKesPeriod());
    }
    IogMlDsaSum6Kes kes = keys.evolveIogKesTo(relativePeriod);

    PaddedVrf.Result vrf =
        PaddedVrf.prove(
            keys.classicalVrfSecret(),
            LeaderElection.vrfInput(slot, epochNonce),
            config.vrfPaddingBytes());

    byte[] poolHash = keys.poolId();
    boolean alreadyIntroduced =
        tracker.introduced(poolHash, keys.hotVkey(), keys.ocertCounter(), keys.ocertKesPeriod());
    byte[] coldVkey = null;
    byte[] ocertSigma = null;
    boolean introduced = false;
    if (!alreadyIntroduced) {
      coldVkey = keys.coldVkeyObject();
      ocertSigma = keys.ocertSignatureObject();
      introduced = true;
    }

    IogPqHeaderCodec.Header header =
        new IogPqHeaderCodec.Header(
            new byte[0],
            new byte[0],
            blockNo,
            slot,
            prevHash == null ? new byte[0] : prevHash.clone(),
            poolHash,
            keys.vrfVkeyBytes(),
            vrf.output(),
            vrf.proof(),
            bodySize,
            bodyHash.clone(),
            keys.hotVkey(),
            keys.ocertCounter(),
            keys.ocertKesPeriod(),
            ocertSigma,
            coldVkey,
            protocolMajor,
            protocolMinor,
            new byte[0]);
    byte[] body = header.canonicalBody();
    byte[] kesSig = kes.sign(relativePeriod, body);
    byte[] headerBytes =
        new CborWriter().writeArrayHeader(2).writeEncoded(body).writeBytes(kesSig).toByteArray();
    if (introduced) {
      tracker.noteIntroduced(
          poolHash, keys.hotVkey(), keys.ocertCounter(), keys.ocertKesPeriod(), slot);
    }
    return new Forged(
        headerBytes, body, kesSig, slot, blockKesPeriod, true, introduced, vrf.output());
  }

}
