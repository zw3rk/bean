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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/**
 * The <b>LeiosNotify</b> mini-protocol of the live Leios testnet (mux id <b>18</b>) — the exact
 * demo wire of {@code LeiosDemoOnlyTestNotify} (ch1bo PR #2074). One pull/credit stream carries EB
 * announcements, fetch offers, and committee votes. Tags ({@code [key, …]}):
 *
 * <pre>
 *   [0]                              MsgLeiosNotificationRequestNext   (consumer)
 *   [1, [ebHash, ebSize]]            MsgLeiosBlockAnnouncement   (pre-w32 form)
 *   [1, [eraIdx, #6.24(rbHeader)]]   MsgLeiosBlockAnnouncement   (w32 form: the announcing RB header)
 *   [2, point, word32 size]          MsgLeiosBlockOffer
 *   [3, point]                       MsgLeiosBlockTxsOffer
 *   [4, [* vote]]                    MsgLeiosVotes   (vote = [rbHash, word16 voterId, sig48])
 *   [5]                              MsgDone
 * </pre>
 *
 * Decoded with the lenient {@link DemoCbor} (the testnet emits fixed-width ints); encoded with
 * bean's canonical {@code CborWriter} (cborg accepts canonical). Leios-testnet respin
 * (prototype-2026w27, PR #2086): a vote is {@code leios_vote = [announcing_rb_hash: bytes32,
 * voter_id: word16, signature: bytes48]} — no slot, no eb_hash; it binds the <b>announcing RB
 * header hash</b>. The server sends singleton vote lists; the codec permits longer lists. See
 * {@code lode/research/leios/respin-wire-2026-07.md} (supersedes the pre-respin vote shape in
 * testnet-wire.md).
 *
 * <p><b>w32 respin — the announcement key changed shape.</b> {@code MsgLeiosBlockAnnouncement} no
 * longer carries a bare {@code [ebHash, ebSize]} pair; it carries the <b>announcing ranking-block
 * header</b>, era-tagged exactly as ChainSync's {@code MsgRollForward} carries one ({@code [eraIdx,
 * #6.24(header)]}, decodable with {@link
 * com.zw3rk.bean.network.protocols.chainsync.BlockHeader#decode}). The {@code (ebHash,
 * ebSize)} the old pair carried is now the header's {@code leios_announcement} — {@code
 * header_body} field 11 of the 12-field Dijkstra layout — and the {@code announcing_rb_hash} the
 * committee votes bind is the Blake2b-256 of that header. Verified live on magic 164 (2026-08-20):
 * a key-1 message decodes to {@code [7, #6.24(896 bytes)]} whose header hash {@code
 * 008908c1…733dd2} is the {@code rbHash} of the votes that follow it, and whose {@code
 * leios_announcement} {@code [659c6a28…56ce0, 46335]} equals the {@code MsgLeiosBlockOffer} that
 * follows it. Both shapes decode here — a peer still speaking the pre-w32 pair is accepted
 * unchanged.
 */
public sealed interface DemoLeiosNotify {

  /** Mux mini-protocol number on the testnet. */
  int MINI_PROTOCOL_ID = 18;

  /** Decoded-resource ceiling for one {@code MsgLeiosVotes} batch. */
  int MAX_VOTES = LeiosResourceLimits.MAX_VOTES_PER_MESSAGE;

  /**
   * The 12-field Dijkstra {@code header_body}: the 10 Praos fields + {@code leios_certified} and
   * {@code leios_announcement}. Mirrors {@code BlockHeader}'s own (private) constant — an interface
   * cannot hold a private field, hence the exported name.
   */
  int LEIOS_HEADER_BODY_FIELDS = 12;

  /** {@code [ebHash, ebSize]} — an announced EB and its byte size. */
  record Announcement(byte[] ebHash, long ebSize) {

    /**
     * The absent announcement — an empty {@code ebHash}. A w32 announcing ranking-block header may
     * announce no EB ({@code leios_announcement = nil}); mirrors {@code BlockHeader}'s empty-hash
     * sentinel for an absent {@code prev_hash} rather than admitting a null into the message.
     */
    public static final Announcement NONE = new Announcement(new byte[0], 0);

    public Announcement {
      ebHash = ebHash.clone();
    }

    /** Whether an EB was actually announced (a present, non-empty {@code ebHash}). */
    public boolean isPresent() {
      return ebHash.length > 0;
    }

    @Override
    public byte[] ebHash() {
      return ebHash;
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Announcement a && a.ebSize == ebSize && Arrays.equals(a.ebHash, ebHash);
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(ebSize) + Arrays.hashCode(ebHash);
    }

    @Override
    public String toString() {
      return "Announcement(eb=" + HexFormat.of().formatHex(ebHash) + ", size=" + ebSize + ")";
    }
  }

  /**
   * A committee vote (testnet respin, PR #2086): {@code leios_vote = [announcing_rb_hash: bytes32,
   * voter_id: word16, signature: bytes48]}. The vote binds the <b>announcing RB header hash</b> —
   * the Blake2b-256 of the ranking-block header that announced the EB being endorsed — not a
   * slot/EB pair; the BLS preimage is the CBOR bytes-encoding of that hash ({@code 0x58 0x20 ‖
   * rbHash}, {@code LeiosDemoTypes.hs} {@code SignableRepresentation RbHash}).
   */
  record Vote(byte[] rbHash, int voterId, byte[] signature) {
    public Vote {
      rbHash = rbHash.clone();
      signature = signature.clone();
    }

    @Override
    public byte[] rbHash() {
      return rbHash;
    }

    @Override
    public byte[] signature() {
      return signature;
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Vote v
          && v.voterId == voterId
          && Arrays.equals(v.rbHash, rbHash)
          && Arrays.equals(v.signature, signature);
    }

    @Override
    public int hashCode() {
      int h = voterId;
      h = 31 * h + Arrays.hashCode(rbHash);
      return 31 * h + Arrays.hashCode(signature);
    }

    /**
     * The verbatim single-vote CBOR array {@code [rbHash, word16 voterId, sig48]} — the same
     * per-vote shape emitted inside a {@link Votes} message. Used as the {@code rawBytes}
     * traceability bytes when this demo-wire vote is normalized into the index (forward-graft
     * #164).
     */
    public byte[] encode() {
      CborWriter w = new CborWriter();
      w.writeArrayHeader(3).writeBytes(rbHash).writeUInt(voterId).writeBytes(signature);
      return w.toByteArray();
    }
  }

  record RequestNext() implements DemoLeiosNotify {}

  /**
   * {@code MsgLeiosBlockAnnouncement}. {@code rbHeader} is the verbatim era-tagged {@code [eraIdx,
   * #6.24(header)]} bytes of the <b>announcing ranking block</b> as sent by a w32 peer — hand it to
   * {@code BlockHeader.decode} for the announcing slot/issuer, and Blake2b-256 it for the {@code
   * announcing_rb_hash} the committee votes bind. It is {@link #NO_HEADER} (empty) for the pre-w32
   * pair form, which carried no header. {@code announcement} is the announced EB, read from the
   * header's {@code leios_announcement} on the w32 form; it is {@link Announcement#NONE} — an
   * empty {@code ebHash} — when the announcing header announced no EB ({@code leios_announcement =
   * nil}, or a 10-field pre-Leios header_body).
   */
  record BlockAnnouncement(Announcement announcement, byte[] rbHeader) implements DemoLeiosNotify {

    /** No announcing header — the pre-w32 {@code [ebHash, ebSize]} pair form. */
    public static final byte[] NO_HEADER = new byte[0];

    public BlockAnnouncement {
      rbHeader = rbHeader.clone();
    }

    /** The pre-w32 form: a bare announced EB, with no announcing ranking-block header. */
    public BlockAnnouncement(Announcement announcement) {
      this(announcement, NO_HEADER);
    }

    @Override
    public byte[] rbHeader() {
      return rbHeader;
    }

    /** Whether this announcement carries the w32 announcing ranking-block header. */
    public boolean hasRbHeader() {
      return rbHeader.length > 0;
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof BlockAnnouncement a
          && a.announcement.equals(announcement)
          && Arrays.equals(a.rbHeader, rbHeader);
    }

    @Override
    public int hashCode() {
      return 31 * announcement.hashCode() + Arrays.hashCode(rbHeader);
    }

    @Override
    public String toString() {
      return "BlockAnnouncement("
          + announcement
          + (hasRbHeader() ? ", rbHeader=" + rbHeader.length + " bytes)" : ")");
    }
  }

  record BlockOffer(DemoPoint point, long ebSize) implements DemoLeiosNotify {}

  record BlockTxsOffer(DemoPoint point) implements DemoLeiosNotify {}

  record Votes(List<Vote> votes) implements DemoLeiosNotify {
    public Votes {
      votes = List.copyOf(votes);
    }
  }

  record Done() implements DemoLeiosNotify {}

  default byte[] encode() {
    CborWriter w = new CborWriter();
    switch (this) {
      case RequestNext ignored -> w.writeArrayHeader(1).writeUInt(0);
      case BlockAnnouncement m -> {
        w.writeArrayHeader(2).writeUInt(1);
        if (m.hasRbHeader()) {
          // w32: re-emit the announcing ranking-block header verbatim — it is the era-tagged
          // [eraIdx, #6.24(header)] item, and the header bytes inside are hashed (the votes' rb
          // hash), so they must not be re-encoded.
          w.writeEncoded(m.rbHeader());
        } else {
          w.writeArrayHeader(2)
              .writeBytes(m.announcement().ebHash())
              .writeUInt(m.announcement().ebSize());
        }
      }
      case BlockOffer m -> {
        w.writeArrayHeader(3).writeUInt(2);
        m.point().encode(w);
        w.writeUInt(m.ebSize());
      }
      case BlockTxsOffer m -> {
        w.writeArrayHeader(2).writeUInt(3);
        m.point().encode(w);
      }
      case Votes m -> {
        w.writeArrayHeader(2).writeUInt(4);
        w.writeArrayHeader(m.votes().size());
        for (Vote v : m.votes()) {
          w.writeArrayHeader(3).writeBytes(v.rbHash()).writeUInt(v.voterId()).writeBytes(
              v.signature());
        }
      }
      case Done ignored -> w.writeArrayHeader(1).writeUInt(5);
    }
    return w.toByteArray();
  }

  static DemoLeiosNotify decode(byte[] bytes) {
    return decode(new DemoCbor(bytes));
  }

  static DemoLeiosNotify decode(DemoCbor r) {
    r.readArrayLen();
    int key = Math.toIntExact(r.readUInt());
    return switch (key) {
      case 0 -> new RequestNext();
      case 1 -> {
        // Both shapes are 2-element arrays; they differ in the first element — a byte string
        // (the pre-w32 ebHash) versus a uint (the w32 ns8 era index). One token of lookahead
        // separates them, so a mixed fleet mid-respin decodes either without a flag.
        int start = r.position();
        r.readArrayLen();
        if (r.peekMajor() == 2) {
          byte[] ebHash = r.readBytes(); // pre-w32: [ebHash, ebSize]
          long ebSize = r.readUInt();
          yield new BlockAnnouncement(new Announcement(ebHash, ebSize));
        }
        r.readUInt(); // w32: [eraIdx, #6.24(rbHeader)] — the era index
        long tag = r.readTag();
        if (tag != 24) {
          throw new IllegalStateException(
              "LeiosNotify announcement: expected the CBOR-in-CBOR tag 24 but found " + tag);
        }
        r.readBytes(); // the header, consumed to advance past it
        byte[] rbHeader = r.slice(start, r.position());
        yield new BlockAnnouncement(announcedEb(rbHeader), rbHeader);
      }
      case 2 -> {
        DemoPoint p = DemoPoint.decode(r);
        long sz = r.readUInt();
        yield new BlockOffer(p, sz);
      }
      case 3 -> new BlockTxsOffer(DemoPoint.decode(r));
      case 4 -> {
        long n = requireDeclaredCount(r.readArrayLen(), MAX_VOTES, "LeiosNotify vote");
        List<Vote> votes = new ArrayList<>((int) n);
        for (long i = 0; i < n; i++) {
          r.readArrayLen(); // 3: [rbHash, voterId, signature]
          byte[] rbHash = r.readBytes();
          int voterId = Math.toIntExact(r.readUInt());
          byte[] sig = r.readBytes();
          votes.add(new Vote(rbHash, voterId, sig));
        }
        yield new Votes(votes);
      }
      case 5 -> new Done();
      default -> throw new IllegalStateException("unexpected LeiosNotify key " + key);
    };
  }

  /**
   * The EB a w32 announcing ranking-block header announces — its {@code leios_announcement} ({@code
   * header_body} field 11): {@code [announced_eb: hash32, announced_eb_size: uint32] / nil}. Reads
   * the era-tagged {@code [eraIdx, #6.24(header)]} bytes with bean's strict reader, exactly as
   * {@code BlockHeader.decode} reads the same item off ChainSync — the header is the KES-signed,
   * canonically-encoded structure, so the leniency {@link DemoCbor} exists for does not apply to
   * it. {@link Announcement#NONE} when the header announces nothing (nil) or predates the Leios
   * header extension (a 10-field {@code header_body}).
   *
   * <p>A header whose CBOR is <em>malformed</em> also yields {@link Announcement#NONE} rather than
   * raising, mirroring {@code HeaderValidator.decodeHeader}'s boundary catch and for the same
   * reason: nothing on the LeiosNotify path guards a single message ({@code
   * LeiosEbFollower.followIntoImpl} has no per-message try, {@code LeiosFollowMain}'s notify thread
   * catches {@code Throwable} and returns), so an escaping decode fault here does not reject one
   * announcement — it ends the consumer. Nothing is lost: the announcing header is carried verbatim
   * on the message, so a caller that wants a verdict on it can decode it itself.
   */
  private static Announcement announcedEb(byte[] ns8Header) {
    try {
      return readAnnouncedEb(ns8Header);
    } catch (CborException malformedHeader) {
      return Announcement.NONE;
    }
  }

  /** {@link #announcedEb}'s body; raises {@link CborException} on bytes that are not a header. */
  private static Announcement readAnnouncedEb(byte[] ns8Header) {
    CborReader r = new CborReader(MemorySegment.ofArray(ns8Header));
    if (r.peekMajorType() == 6) { // an outer tag-24 wrapper, as BlockHeader.decode also tolerates
      r = new CborReader(r.readCborInCbor());
    }
    r.readArrayHeader(); // [eraIndex, eraHeader]
    r.readUInt(); // the era index — the announcement is era-agnostic; the field count decides
    CborReader h = (r.peekMajorType() == 6) ? new CborReader(r.readCborInCbor()) : r;
    h.readArrayHeader(); // header = [header_body, body_signature]
    if (h.readArrayHeader() < LEIOS_HEADER_BODY_FIELDS) {
      return Announcement.NONE; // a pre-Leios 10-field header_body announces nothing
    }
    for (int i = 0; i < 11; i++) {
      h.skipValue(); // the 10 Praos fields, then 10 leios_certified
    }
    if (h.peekMajorType() == 7) {
      h.readNull(); // 11 leios_announcement = nil
      return Announcement.NONE;
    }
    h.readArrayHeader(); // [announced_eb, announced_eb_size]
    byte[] ebHash = h.readByteString().toArray(ValueLayout.JAVA_BYTE);
    return new Announcement(ebHash, h.readUInt());
  }

  /**
   * Gate a <b>peer-declared</b> count before it drives an allocation or a loop bound — the same
   * idiom {@code DemoLeiosFetch.requireDeclaredCount} uses. Defense in depth: {@code
   * MuxChannel.receiveItem} pre-scans the whole item, so a declared count today cannot outrun the
   * bytes behind it, but that leaves the codec's own safety a property of its caller. A negative
   * count is CBOR's indefinite-length marker, which this batch shape does not use.
   */
  private static long requireDeclaredCount(long count, int max, String label) {
    if (count < 0 || count > max) {
      throw new IllegalStateException(label + " limit exceeded: " + count + " > " + max);
    }
    return count;
  }
}
