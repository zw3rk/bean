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
package com.zw3rk.bean.network.protocols.leios.demo;

import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/**
 * The rc-2026w41 <b>offer discipline</b> of LeiosNotify: when a peer may offer an endorser block
 * (EB), and what an offer must say. Both sides live here, so the rule is written once.
 *
 * <p>The rule is ouroboros-consensus {@code 5cc95f4c} (rc-2026w41). The w36 line ({@code 7db3f7c0}
 * / {@code cbd10033}) has none of it, so everything here applies under {@link
 * com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration#W41} only. The
 * cardano-ledger trees bean pins ({@code a8202cd7f3}, {@code cardano-ledger-conway-1.22.1.0}) carry
 * no Leios mini-protocol at all.
 *
 * <p><b>Sending</b> ({@code hLeiosNotifyServer}, {@code
 * ouroboros-consensus-diffusion/.../Ouroboros/Consensus/Network/NodeToNode.hs:766-932}): an offer
 * goes to a peer only after the announcement of its EB went to that same peer ({@code
 * olnAnnounced}, {@code :783-806, 886-895}), each part (body, closure) at most once per connection
 * ({@code :897-907, 925}), and only while {@link #mayOffer} holds ({@code leiosOfferRelayDecision},
 * {@code LeiosDemoLogic.hs:2349-2359}). An offer that fails any of these is dropped, not delayed.
 * The offered size is the EB's reference-list size, {@link #offeredSize} ({@code
 * encodeLeiosEbSize}, {@code Ouroboros/Consensus/Leios/Types.hs:269-272}; stored as {@code
 * AcquiredEb point ebBytesSize}, {@code Storage/LeiosDB/Impl/SQLite/Insert.hs:203, 209}).
 *
 * <p><b>Receiving</b> ({@link Receiver}; {@code checkLeiosBlockOffer} and {@code
 * checkLeiosClosureOffer}, {@code LeiosDemoLogic.hs:2203-2272}): an offer below the slot this
 * peer's state is pruned to, a repeated offer, a body offer of size 0 or above {@value
 * #MAX_OFFERED_EB_BYTES}, or an offer of an EB this peer did not announce on this connection is a
 * violation. Upstream disconnects the peer ({@code ExnLeiosInvalidOffer}, {@code :1871-1890}); bean
 * ends the Leios mini-protocol, as it does for every Leios violation, so the consensus-critical
 * protocols on the same bearer are untouched.
 */
public final class LeiosOfferDiscipline {

  /**
   * {@code defaultLeiosMinOfferLead}: an hour of one-second slots ({@code
   * LeiosDemoLogic.hs:2380-2381} at {@code 5cc95f4c}). A node setting, not a protocol parameter
   * (cardano-node {@code 715b8d2a} {@code
   * cardano-node/src/Cardano/Node/Configuration/Leios.hs:40-60}, config key {@code
   * LeiosMinOfferLead}, {@code POM.hs:435}).
   */
  public static final long DEFAULT_MIN_OFFER_LEAD = 3_600L;

  /**
   * {@code maxLeiosEbBytesSize}: no EB may be larger, so no body offer may claim more ({@code
   * LeiosDemoOnlyTestFetch.hs:217-218}, used at {@code LeiosDemoLogic.hs:2212-2223}).
   */
  public static final long MAX_OFFERED_EB_BYTES = LeiosResourceLimits.W41_MAX_EB_BYTES;

  /**
   * An immutable tip at Origin. Upstream reads Origin as slot 0 when it decides an offer ({@code
   * withOrigin (SlotNo 0)}, {@code LeiosDemoLogic.hs:2358}) and does not prune at Origin ({@code
   * :2165-2182}); slot 0 does both.
   */
  public static final LongSupplier ORIGIN = () -> 0L;

  /**
   * The most announced points one connection's state keeps. Upstream bounds it only by pruning to
   * the immutable tip; this bound keeps a connection whose immutable tip is not known (Origin)
   * finite, far above the announcements an honest peer makes between two prunes.
   */
  static final int MAX_TRACKED_POINTS = 8_192;

  /** Points in slot order, then by EB hash: the order upstream's {@code LeiosPoint} sorts in. */
  static final Comparator<DemoPoint> POINT_ORDER =
      Comparator.comparingLong(DemoPoint::slot)
          .thenComparing(DemoPoint::ebHash, Arrays::compareUnsigned);

  private static final byte[] NO_HASH = new byte[0];

  private LeiosOfferDiscipline() {}

  /**
   * The offer lead a sender applies on a {@code generation} link. rc-2026w49 dropped the lead:
   * its release notes say {@code LeiosMinOfferLead} "is ignored: this node has no such limit"
   * (ouroboros-leios {@code b7e5a9447}, {@code CHANGELOG.md:33}), the pinned ouroboros-consensus
   * {@code a65b396b} has no such setting, and its server relays every notification of its log
   * ({@code leiosNotifyServer}, {@code
   * Ouroboros/Consensus/Network/NodeToNode/LeiosNotify.hs:191-223}).
   * Keeping the w41 default of {@value #DEFAULT_MIN_OFFER_LEAD} slots there withholds every offer
   * on a chain younger than an hour past its immutable tip, so no peer fetches bean's EBs and none
   * of them certifies. W41/W42 keep the configured lead.
   */
  public static long effectiveMinOfferLead(
      LeiosResourceLimits.WireGeneration generation, long configured) {
    return generation == LeiosResourceLimits.WireGeneration.W49 ? 0L : configured;
  }

  /**
   * Whether an EB of {@code ebSlot} may be offered: {@code ebSlot >= immutableTipSlot +
   * minOfferLead} ({@code leiosOfferRelayDecision}, {@code LeiosDemoLogic.hs:2357-2359}). A
   * negative tip is Origin, read as slot 0. Written without the addition, so a huge lead cannot
   * overflow into "offer everything".
   */
  public static boolean mayOffer(long ebSlot, long immutableTipSlot, long minOfferLead) {
    long tip = Math.max(0L, immutableTipSlot);
    return ebSlot >= tip && ebSlot - tip >= minOfferLead;
  }

  /**
   * The size an offer of {@code eb} states: its reference list's encoded size, {@code
   * cborIntBytesSize(n) + Σ(34 + cborIntBytesSize(txSize))} ({@code encodeLeiosEbSize}). It is not
   * the closure's byte sum.
   */
  public static long offeredSize(DemoLeiosFetch.Block eb) {
    return DemoLeiosFetch.announcedEbSize(eb.references());
  }

  /**
   * The point an announcement announces: the announcing header's slot and the EB hash of its {@code
   * leios_announcement} ({@code processAnnouncementCentrally}, {@code LeiosDemoLogic.hs:1841-1843}:
   * "The announced EB's slot is the announcing header's own slot"). Empty when the message carries
   * no header, the header announces nothing, or the header does not decode.
   */
  public static Optional<DemoPoint> announcedPoint(DemoLeiosNotify.BlockAnnouncement announcement) {
    if (!announcement.hasRbHeader() || !announcement.announcement().isPresent()) {
      return Optional.empty();
    }
    try {
      BlockHeader header = BlockHeader.decode(announcement.rbHeader());
      if (!header.isParsed()) {
        return Optional.empty();
      }
      return Optional.of(new DemoPoint(header.slot(), announcement.announcement().ebHash()));
    } catch (RuntimeException malformed) {
      return Optional.empty();
    }
  }

  /** The smallest point at {@code slot}: every point below it has a lower slot. */
  static DemoPoint floor(long slot) {
    return new DemoPoint(slot, NO_HASH);
  }

  /**
   * One LeiosNotify connection's offer state on the <b>receiving</b> side: upstream's {@code
   * LeiosNotifyPeerState} ({@code LeiosDemoLogic.hs:2141-2182}) and the two offer checks. Not
   * thread-safe: one consumer loop owns it, for the life of one connection.
   */
  public static final class Receiver {

    private static final int OFFERED_BODY = 1;
    private static final int OFFERED_CLOSURE = 2;

    private final LongSupplier immutableTipSlot;

    private final Predicate<DemoLeiosNotify.BlockAnnouncement> announcementValidator;

    /** {@code lnpsPruneSlot}: the slot announcements and offers are pruned up to. */
    private long pruneSlot;

    /**
     * {@code lnpsAnnouncements} and {@code lnpsOffers} together: every point this peer announced,
     * with the parts it has offered. An offer is recorded only for an announced point, so one map
     * holds both and prunes them together.
     */
    private final TreeMap<DemoPoint, Integer> announced = new TreeMap<>(POINT_ORDER);

    /**
     * The last announcement this connection accepted and the point it computed to, so a consumer
     * that already held the announcement to the discipline (every W41 message passes through {@link
     * #accept}) can reuse the decoded point instead of decoding the header twice — once here, once
     * at the store.
     */
    private DemoLeiosNotify.BlockAnnouncement lastAnnouncement;

    private Optional<DemoPoint> lastAnnouncedPoint = Optional.empty();

    /**
     * @param immutableTipSlot this node's immutable tip slot, read before each check; {@link
     *     #ORIGIN} where it is not known
     */
    public Receiver(LongSupplier immutableTipSlot) {
      this(immutableTipSlot, a -> true);
    }

    /**
     * @param immutableTipSlot this node's immutable tip slot, read before each check; {@link
     *     #ORIGIN} where it is not known
     * @param announcementValidator whether a received announcement is valid; an invalid
     *     announcement is refused with {@code ExnLeiosInvalidAnnouncement} before it is recorded
     */
    public Receiver(
        LongSupplier immutableTipSlot,
        Predicate<DemoLeiosNotify.BlockAnnouncement> announcementValidator) {
      this.immutableTipSlot =
          java.util.Objects.requireNonNull(immutableTipSlot, "immutableTipSlot");
      this.announcementValidator =
          java.util.Objects.requireNonNull(announcementValidator, "announcementValidator");
    }

    /**
     * Hold one producer message to the discipline: record an announcement, check an offer. Votes
     * and the termination messages pass untouched.
     *
     * @return {@code message}
     * @throws ProtocolException when an offer breaks one of the four rules
     */
    public DemoLeiosNotify accept(DemoLeiosNotify message) {
      switch (message) {
        case DemoLeiosNotify.BlockAnnouncement a -> onAnnouncement(a);
        case DemoLeiosNotify.BlockOffer o -> checkBlockOffer(o.point(), o.ebSize());
        case DemoLeiosNotify.BlockTxsOffer t -> checkClosureOffer(t.point());
        default -> {
          // votes, MsgCanceled, MsgDone: not offers
        }
      }
      return message;
    }

    /**
     * Record what this peer announced, then prune to the immutable tip, in upstream's order ({@code
     * NodeToNode.hs:658-705}: the per-peer state is extended, then pruned). Validating the
     * announcement itself (age, header, repeats) is not part of the offer discipline.
     */
    public void onAnnouncement(DemoLeiosNotify.BlockAnnouncement announcement) {
      if (!announcementValidator.test(announcement)) {
        throw new ProtocolException(
            "LeiosNotify: rejected BlockAnnouncement (ExnLeiosInvalidAnnouncement)");
      }
      Optional<DemoPoint> announced = announcedPoint(announcement);
      announced.ifPresent(p -> this.announced.putIfAbsent(p, 0));
      lastAnnouncement = announcement;
      lastAnnouncedPoint = announced;
      prune();
      while (this.announced.size() > MAX_TRACKED_POINTS) {
        this.announced.pollFirstEntry();
      }
    }

    /**
     * The point {@code announcement} announces, reusing the decode {@link #onAnnouncement} already
     * ran when this connection held it to the discipline (reference equality — a different object
     * announcing the same point decodes again, which is still exact).
     */
    Optional<DemoPoint> announcedPointOf(DemoLeiosNotify.BlockAnnouncement announcement) {
      return announcement == lastAnnouncement ? lastAnnouncedPoint : announcedPoint(announcement);
    }

    /**
     * {@code checkLeiosBlockOffer} ({@code LeiosDemoLogic.hs:2203-2234}), after pruning to the
     * immutable tip ({@code NodeToNode.hs:629-641}), in upstream's order: too old, repeated, size,
     * unannounced.
     */
    public void checkBlockOffer(DemoPoint point, long size) {
      prune();
      if (point.slot() < pruneSlot) {
        throw tooOld(point);
      }
      Integer parts = announced.get(point);
      if (parts != null && (parts & OFFERED_BODY) != 0) {
        throw new ProtocolException(
            "LeiosNotify: a second body offer of " + point + " (ExnLeiosRepeatedOffer)");
      }
      // A size is a Word32 on the wire; a negative long is a value no Word32 decodes to.
      if (size <= 0 || size > MAX_OFFERED_EB_BYTES) {
        throw new ProtocolException(
            "LeiosNotify: a body offer of "
                + point
                + " claims "
                + Long.toUnsignedString(size)
                + " bytes, outside 1.."
                + MAX_OFFERED_EB_BYTES
                + " (ExnLeiosBlockOfferTooBig)");
      }
      if (parts == null) {
        throw new ProtocolException(
            "LeiosNotify: a body offer of "
                + point
                + " that this peer did not announce (ExnLeiosBlockOfferWithoutAnnouncement)");
      }
      announced.put(point, parts | OFFERED_BODY);
    }

    /**
     * {@code checkLeiosClosureOffer} ({@code LeiosDemoLogic.hs:2252-2272}), after pruning: too old,
     * repeated, unannounced. Independent of the body offer: either may come first, or alone.
     */
    public void checkClosureOffer(DemoPoint point) {
      prune();
      if (point.slot() < pruneSlot) {
        throw tooOld(point);
      }
      Integer parts = announced.get(point);
      if (parts != null && (parts & OFFERED_CLOSURE) != 0) {
        throw new ProtocolException(
            "LeiosNotify: a second closure offer of " + point + " (ExnLeiosRepeatedOffer)");
      }
      if (parts == null) {
        throw new ProtocolException(
            "LeiosNotify: a closure offer of "
                + point
                + " that this peer did not announce (ExnLeiosClosureOfferWithoutAnnouncement)");
      }
      announced.put(point, parts | OFFERED_CLOSURE);
    }

    private ProtocolException tooOld(DemoPoint point) {
      return new ProtocolException(
          "LeiosNotify: an offer of "
              + point
              + " below the immutable tip slot "
              + pruneSlot
              + " (ExnLeiosOfferTooOld)");
    }

    /**
     * {@code pruneLeiosNotifyPeerStateToImmTip} ({@code LeiosDemoLogic.hs:2162-2182}): once the
     * immutable tip passes the prune slot, drop every announcement and offer below the tip.
     */
    private void prune() {
      long tip = immutableTipSlot.getAsLong();
      if (tip > pruneSlot) {
        pruneSlot = tip;
        announced.headMap(floor(tip)).clear();
      }
    }
  }
}
