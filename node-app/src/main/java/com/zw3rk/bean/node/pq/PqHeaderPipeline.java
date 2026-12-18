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
import com.zw3rk.bean.consensus.IogPqHeaderValidator;
import com.zw3rk.bean.consensus.PqHeaderValidator;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.crypto.pq.PqProfile;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.IogPqHeaderCodec;
import com.zw3rk.bean.network.protocols.chainsync.PqHeaderCodec;
import com.zw3rk.bean.node.PeerHeaderValidator;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.Optional;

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
    if (PqConfig.isIog(config)) {
      return checkIog(rawHeader, ctx, config);
    }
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

  /** The IOG-profile arm of {@link #check(byte[], Context, PqConfig)}. */
  private static PqHeaderValidator.Result checkIog(byte[] rawHeader, Context ctx, PqConfig config) {
    IogPqHeaderCodec.Header header;
    try {
      header = IogPqHeaderCodec.read(new CborReader(MemorySegment.ofArray(rawHeader)));
    } catch (RuntimeException malformed) {
      return new PqHeaderValidator.Result(
          Optional.of(PqHeaderValidator.Refusal.MALFORMED),
          "IOG PQ header decode failed: " + malformed.getMessage(),
          false);
    }
    return checkIog(header, ctx, config);
  }

  /** Judge an already-decoded IOG-profile header. */
  public static PqHeaderValidator.Result checkIog(
      IogPqHeaderCodec.Header header, Context ctx, PqConfig config) {
    IogPqHeaderValidator.Input in =
        new IogPqHeaderValidator.Input(
            header.slot(),
            header.issuerHash(),
            header.hotVkey(),
            header.counter(),
            header.kesPeriod(),
            header.ocertSigma(),
            header.coldVkey(),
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
            ctx.tracker() == null
                ? null
                : (issuerHash, hotVkey, counter, kesPeriod) ->
                    ctx.tracker().introduced(issuerHash, hotVkey, counter, kesPeriod));
    IogPqHeaderValidator.Result result = IogPqHeaderValidator.check(in, config);
    if (result.accepted() && result.reuseIntroduced() && ctx.tracker() != null) {
      ctx.tracker()
          .noteIntroduced(
              header.poolKeyHash(),
              header.hotVkey(),
              header.counter(),
              header.kesPeriod(),
              header.slot());
    }
    return new PqHeaderValidator.Result(result.refusal(), result.detail(), result.reuseIntroduced());
  }

  /**
   * Seed {@code tracker} from every header stored in {@code chainDb} — the DB-resume replay.
   * A fresh tracker knows no introductions, so on a resumed PQ store the peer's next
   * OpCert-reuse header was refused ({@code PQ_OPCERT_REUSE_NO_ANCESTOR}) until the chain
   * re-introduced the certificate; replaying the stored headers restores exactly the
   * introductions the pre-restart process had recorded. Stored headers are read through the
   * unified {@link ChainDb#next(byte[])} walk (volatile fragment and immutable store alike);
   * a stored header that does not decode under {@code profile} is skipped.
   *
   * @return how many stored headers carried an introduction
   */
  public static int seedTrackerFromChainDb(PqOpCertTracker tracker, ChainDb chainDb, PqProfile profile) {
    return seedTrackerFromChainDb(tracker, chainDb, profile, null);
  }

  /**
   * As {@link #seedTrackerFromChainDb(PqOpCertTracker, ChainDb, PqProfile)}, seeding only the
   * stored prefix up to and including {@code upToHashInclusive} (null/empty seeds the whole
   * store). The bound keeps a fork candidate honest: seeding past the common ancestor would
   * credit introductions from blocks that are not its ancestors. An {@code upTo} block that is
   * not itself stored (an unstored snapshot base) bounds the walk at its stored successor —
   * its {@code prevHash} — so nothing past the anchor is seeded.
   *
   * @return how many stored headers at or below the bound carried an introduction
   */
  public static int seedTrackerFromChainDb(
      PqOpCertTracker tracker, ChainDb chainDb, PqProfile profile, byte[] upToHashInclusive) {
    boolean bounded = upToHashInclusive != null && upToHashInclusive.length > 0;
    long upToBlockNo =
        bounded
            ? chainDb.get(upToHashInclusive).map(b -> b.blockNo()).orElse(Long.MAX_VALUE)
            : Long.MAX_VALUE;
    int seeded = 0;
    Optional<ImmutableDb.StoredBlock> current = chainDb.next(null);
    while (current.isPresent()) {
      ImmutableDb.StoredBlock block = current.get();
      if (bounded
          && upToBlockNo == Long.MAX_VALUE
          && !Arrays.equals(block.hash(), upToHashInclusive)) {
        // The bound is not a stored block: stop before its first stored successor.
        try {
          if (Arrays.equals(BlockHeader.decode(block.header()).prevHash(), upToHashInclusive)) {
            break;
          }
        } catch (RuntimeException undecodable) {
          // Fall through: the hash bound below still stops the walk at the anchor itself.
        }
      }
      if (block.blockNo() > upToBlockNo) {
        break;
      }
      if (seedFromStoredHeader(tracker, block.header(), profile)) {
        seeded++;
      }
      if (bounded && Arrays.equals(block.hash(), upToHashInclusive)) {
        break;
      }
      current = chainDb.next(block.hash());
    }
    return seeded;
  }

  private static boolean seedFromStoredHeader(PqOpCertTracker tracker, byte[] storedHeader, PqProfile profile) {
    // Stored headers may be the bare [body, sig] or the ns8 era-tagged form the forge loop
    // writes; BlockHeader.decode unwraps the latter and its rawHeader is the bare header.
    try {
      BlockHeader summary = BlockHeader.decode(storedHeader);
      if (summary.isParsed() && summary.rawHeader() != null && summary.rawHeader().length > 0) {
        if (tracker.noteHeaderBytes(summary.rawHeader(), profile)) {
          return true;
        }
      }
    } catch (RuntimeException undecodable) {
      // Fall through to the manual unwrap below (e.g. a Dijkstra-armed stored header in a
      // process that does not run the Dijkstra intake).
    }
    // Manual ns8 unwrap: [eraIndex, #6.24(header)] -> header.
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(storedHeader));
      if (r.readArrayHeader() == 2) {
        r.readUInt();
        if (r.peekMajorType() == 6
            && tracker.noteHeaderBytes(
                r.readCborInCbor().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE), profile)) {
          return true;
        }
      }
    } catch (RuntimeException undecodable) {
      // Fall through to the bare-bytes attempt below.
    }
    return tracker.noteHeaderBytes(storedHeader, profile);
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
