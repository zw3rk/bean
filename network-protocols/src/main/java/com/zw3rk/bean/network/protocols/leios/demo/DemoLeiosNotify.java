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
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.lang.foreign.MemorySegment;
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
 *
 * <p><b>Tag table per wire generation.</b> The table above is {@link WireGeneration#W36}, what
 * {@link #encode()} and {@link #decode(byte[])} speak. rc-2026w41 ({@link WireGeneration#W41};
 * ouroboros-consensus {@code 5cc95f4c}, {@code LeiosDemoOnlyTestNotify.hs:297-336} encoder, {@code
 * :353-396} decoder) renumbers every message from 0 and adds two:
 *
 * <pre>
 *   [0]                              MsgDone          (now the SERVER's: StQuit → StDone)
 *   [1]                              MsgQuit          (consumer: StIdle → StQuit)
 *   [2]                              MsgCanceled      (producer: StBusy → StIdle)
 *   [3]                              MsgLeiosNotificationRequestNext
 *   [4, [eraIdx, #6.24(rbHeader)]]   MsgLeiosBlockAnnouncement   (the header form only)
 *   [5, point, word32 size]          MsgLeiosBlockOffer
 *   [6, point]                       MsgLeiosBlockTxsOffer
 *   [7, [* vote]]                    MsgLeiosVotes
 * </pre>
 *
 * The W41 decoder keys on {@code (tag, list length)} as upstream's does, so a known tag with the
 * wrong length is refused. {@link Quit} and {@link Canceled} have no W36 encoding. This codec is
 * stateless: which side may send which message is the protocol driver's concern.
 */
public sealed interface DemoLeiosNotify {

  /** Mux mini-protocol number on the testnet. */
  int MINI_PROTOCOL_ID = 18;

  /** Decoded-resource ceiling for one {@code MsgLeiosVotes} batch. */
  int MAX_VOTES = LeiosResourceLimits.MAX_VOTES_PER_MESSAGE;

  /**
   * Frozen per-batch vote cap: {@code maxLeiosVotesPerMessage = 16} (leiosnotify.cddl {@code
   * msgLeiosVotes = [7, [1*16 vote]]} at ouroboros-consensus {@code b7e5a9447}). A batch carries
   * at least one vote.
   */
  int MAX_VOTES_W49 = 16;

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
      // [bstr32, word16, sig48]: heads + payloads, no regrow.
      CborWriter w = new CborWriter(96);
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
   * header's {@code leios_announcement} on the w32 form; it is {@link Announcement#NONE} — an empty
   * {@code ebHash} — when the announcing header announced no EB ({@code leios_announcement = nil},
   * or a 10-field pre-Leios header_body).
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

  /**
   * {@code MsgDone}. Under {@link WireGeneration#W36} the consumer sends it ({@code [5]}, {@code
   * StIdle → StDone}); under {@link WireGeneration#W41} the producer sends it ({@code [0]}, {@code
   * StQuit → StDone}) to answer {@link Quit}.
   */
  record Done() implements DemoLeiosNotify {}

  /**
   * {@code MsgQuit [1]}, rc-2026w41 only: the consumer asks to end the protocol ({@code StIdle →
   * StQuit}). It has no W36 encoding.
   */
  record Quit() implements DemoLeiosNotify {}

  /**
   * {@code MsgCanceled [2]}, rc-2026w41 only: after {@link Quit}, the producer answers a still
   * outstanding {@link RequestNext} with no content ({@code StBusy → StIdle}). It has no W36
   * encoding.
   */
  record Canceled() implements DemoLeiosNotify {}

  /** Encode on the {@link WireGeneration#W36} table, the wire bean has always spoken. */
  default byte[] encode() {
    return encode(WireGeneration.W36);
  }

  /**
   * Encode on {@code wire}'s tag table.
   *
   * @throws IllegalArgumentException for a message {@code wire} does not have: {@link Quit} or
   *     {@link Canceled} under W36, the pre-w32 announcement pair under W41
   */
  default byte[] encode(WireGeneration wire) {
    int key = key(this, wire);
    CborWriter w = new CborWriter(encodeCapacity());
    switch (this) {
      case RequestNext ignored -> w.writeArrayHeader(1).writeUInt(key);
      case BlockAnnouncement m -> {
        w.writeArrayHeader(2).writeUInt(key);
        if (m.hasRbHeader()) {
          // w32: re-emit the announcing ranking-block header verbatim — it is the era-tagged
          // [eraIdx, #6.24(header)] item, and the header bytes inside are hashed (the votes' rb
          // hash), so they must not be re-encoded.
          w.writeEncoded(m.rbHeader());
        } else if (wire.atLeast(WireGeneration.W41)) {
          throw new IllegalArgumentException(
              "LeiosNotify announcement: the pre-w32 [ebHash, ebSize] pair has no W41 encoding");
        } else {
          w.writeArrayHeader(2)
              .writeBytes(m.announcement().ebHash())
              .writeUInt(m.announcement().ebSize());
        }
      }
      case BlockOffer m -> {
        w.writeArrayHeader(3).writeUInt(key);
        m.point().encode(w);
        w.writeUInt(m.ebSize());
      }
      case BlockTxsOffer m -> {
        w.writeArrayHeader(2).writeUInt(key);
        m.point().encode(w);
      }
      case Votes m -> {
        if (wire.atLeast(WireGeneration.W49)
            && (m.votes().isEmpty() || m.votes().size() > MAX_VOTES_W49)) {
          // Frozen shape: [1*16 vote]. The pre-freeze wire also encoded the empty and
          // oversized batches.
          throw new IllegalArgumentException(
              "LeiosNotify MsgLeiosVotes on the W49 wire carries 1..16 votes, got "
                  + m.votes().size());
        }
        w.writeArrayHeader(2).writeUInt(key);
        w.writeArrayHeader(m.votes().size());
        for (Vote v : m.votes()) {
          w.writeArrayHeader(3)
              .writeBytes(v.rbHash())
              .writeUInt(v.voterId())
              .writeBytes(v.signature());
        }
      }
      case Done ignored -> w.writeArrayHeader(1).writeUInt(key);
      case Quit ignored -> w.writeArrayHeader(1).writeUInt(key);
      case Canceled ignored -> w.writeArrayHeader(1).writeUInt(key);
    }
    return w.toByteArray();
  }

  /**
   * {@code m}'s tag on {@code wire}'s table: W36 = ouroboros-consensus {@code 7db3f7c0} / {@code
   * cbd10033} {@code LeiosDemoOnlyTestNotify.hs:263-290}; W41 = {@code 5cc95f4c} {@code :303-336}.
   */
  /** Pre-size the encode writer so the byte-carrying shapes never regrow. */
  private int encodeCapacity() {
    return switch (this) {
      case RequestNext ignored -> 8;
      case BlockAnnouncement m ->
          m.hasRbHeader() ? 16 + m.rbHeader().length : 64 + m.announcement().ebHash().length;
      case BlockOffer ignored -> 80;
      case BlockTxsOffer ignored -> 64;
      // One array head plus, per vote, the [rbHash32, voterId, sig] triple; the
      // signature is 48 bytes (BLS) or a CIP-0206 object (~670 bytes) on a PQ network.
      case Votes m -> {
        int capacity = 16;
        for (Vote v : m.votes()) {
          capacity += 40 + v.signature().length;
        }
        yield capacity;
      }
      case Done ignored -> 8;
      case Quit ignored -> 8;
      case Canceled ignored -> 8;
    };
  }

  private static int key(DemoLeiosNotify m, WireGeneration wire) {
    return switch (wire) {
      case W36 ->
          switch (m) {
            case RequestNext ignored -> 0;
            case BlockAnnouncement ignored -> 1;
            case BlockOffer ignored -> 2;
            case BlockTxsOffer ignored -> 3;
            case Votes ignored -> 4;
            case Done ignored -> 5;
            case Quit ignored ->
                throw new IllegalArgumentException("LeiosNotify MsgQuit has no W36 encoding");
            case Canceled ignored ->
                throw new IllegalArgumentException("LeiosNotify MsgCanceled has no W36 encoding");
          };
      // W49 keeps the W41 numbers (leiosnotify.cddl at ouroboros-consensus b7e5a9447).
      case W41, W42, W49 ->
          switch (m) {
            case Done ignored -> 0;
            case Quit ignored -> 1;
            case Canceled ignored -> 2;
            case RequestNext ignored -> 3;
            case BlockAnnouncement ignored -> 4;
            case BlockOffer ignored -> 5;
            case BlockTxsOffer ignored -> 6;
            case Votes ignored -> 7;
          };
    };
  }

  /** Decode on the {@link WireGeneration#W36} table. */
  static DemoLeiosNotify decode(byte[] bytes) {
    return decode(new DemoCbor(bytes));
  }

  /** Decode on {@code wire}'s table. */
  static DemoLeiosNotify decode(byte[] bytes, WireGeneration wire) {
    return decode(new DemoCbor(bytes), wire);
  }

  /** Decode on the {@link WireGeneration#W36} table. */
  static DemoLeiosNotify decode(DemoCbor r) {
    return decode(r, WireGeneration.W36);
  }

  /** Decode on {@code wire}'s table; see the class doc. */
  static DemoLeiosNotify decode(DemoCbor r, WireGeneration wire) {
    return switch (wire) {
      case W36 -> decodeW36(r);
      case W41, W42 -> decodeW41(r);
      case W49 -> decodeW49(r);
    };
  }

  /**
   * W49 LeiosNotify (ouroboros-leios {@code b7e5a9447}, leiosnotify.cddl): the W41 tag table with
   * one frozen gate — {@code MsgLeiosVotes} carries 1..16 votes ({@code [1*16 vote]}, {@code
   * maxLeiosVotesPerMessage = 16}). The empty and oversized batches the pre-freeze wire decoded
   * are refused.
   */
  private static DemoLeiosNotify decodeW49(DemoCbor r) {
    long length = r.readArrayLen();
    long key = r.readUInt();
    if (length != w41Length(key)) {
      throw new IllegalStateException(
          "unexpected LeiosNotify key (" + key + ", length " + length + ") on the W49 wire");
    }
    return switch ((int) key) {
      case 0 -> new Done();
      case 1 -> new Quit();
      case 2 -> new Canceled();
      case 3 -> new RequestNext();
      case 4 -> readAnnouncement(r, false);
      case 5 -> {
        DemoPoint p = DemoPoint.decode(r);
        long sz = r.readUInt();
        yield new BlockOffer(p, requireWord32EbSize(sz));
      }
      case 6 -> new BlockTxsOffer(DemoPoint.decode(r));
      case 7 -> readVotesW49(r);
      default -> throw new IllegalStateException("unexpected LeiosNotify key " + key);
    };
  }

  /** The W36 decoder, unchanged: it reads the tag and ignores the list length. */
  private static DemoLeiosNotify decodeW36(DemoCbor r) {
    r.readArrayLen();
    int key = Math.toIntExact(r.readUInt());
    return switch (key) {
      case 0 -> new RequestNext();
      case 1 -> readAnnouncement(r, true);
      case 2 -> {
        DemoPoint p = DemoPoint.decode(r);
        long sz = r.readUInt();
        yield new BlockOffer(p, requireWord32EbSize(sz));
      }
      case 3 -> new BlockTxsOffer(DemoPoint.decode(r));
      case 4 -> readVotes(r);
      case 5 -> new Done();
      default -> throw new IllegalStateException("unexpected LeiosNotify key " + key);
    };
  }

  /**
   * The W41 decoder: as upstream's ({@code 5cc95f4c} {@code LeiosDemoOnlyTestNotify.hs:353-396}),
   * it accepts a tag only with its own list length, and only a definite-length list.
   */
  private static DemoLeiosNotify decodeW41(DemoCbor r) {
    long length = r.readArrayLen();
    long key = r.readUInt();
    if (length != w41Length(key)) {
      throw new IllegalStateException(
          "unexpected LeiosNotify key (" + key + ", length " + length + ") on the W41 wire");
    }
    return switch ((int) key) {
      case 0 -> new Done();
      case 1 -> new Quit();
      case 2 -> new Canceled();
      case 3 -> new RequestNext();
      case 4 -> readAnnouncement(r, false);
      case 5 -> {
        DemoPoint p = DemoPoint.decode(r);
        long sz = r.readUInt();
        yield new BlockOffer(p, requireWord32EbSize(sz));
      }
      case 6 -> new BlockTxsOffer(DemoPoint.decode(r));
      case 7 -> readVotes(r);
      default -> throw new IllegalStateException("unexpected LeiosNotify key " + key);
    };
  }

  /**
   * The list length W41 gives {@code key}, or -2 for a key it does not have (-1 is the reader's
   * indefinite-length marker, which no W41 message uses).
   */
  private static long w41Length(long key) {
    if (key >= 0 && key <= 3) {
      return 1;
    }
    if (key == 4 || key == 6 || key == 7) {
      return 2;
    }
    return key == 5 ? 3 : -2;
  }

  /**
   * The announcement payload. Both W36 shapes are 2-element arrays; they differ in the first
   * element — a byte string (the pre-w32 ebHash) versus a uint (the w32 ns8 era index). One token
   * of lookahead separates them, so a mixed fleet mid-respin decodes either without a flag. W41 has
   * the header form only ({@code encodeNodeToNode} of the header).
   */
  private static BlockAnnouncement readAnnouncement(DemoCbor r, boolean preW32PairAllowed) {
    int start = r.position();
    r.readArrayLen();
    if (r.peekMajor() == 2) {
      if (!preW32PairAllowed) {
        throw new IllegalStateException(
            "LeiosNotify announcement: the pre-w32 [ebHash, ebSize] pair is not a W41 shape");
      }
      byte[] ebHash = r.readBytes(); // pre-w32: [ebHash, ebSize]
      long ebSize = r.readUInt();
      return new BlockAnnouncement(new Announcement(ebHash, ebSize));
    }
    r.readUInt(); // w32: [eraIdx, #6.24(rbHeader)] — the era index
    long tag = r.readTag();
    if (tag != 24) {
      throw new IllegalStateException(
          "LeiosNotify announcement: expected the CBOR-in-CBOR tag 24 but found " + tag);
    }
    r.skipBytes(); // the header, consumed to advance past it
    byte[] rbHeader = r.slice(start, r.position());
    return new BlockAnnouncement(announcedEb(rbHeader), rbHeader);
  }

  /** The compression flag: the top bit of a compressed G1 point's first byte (ZCash encoding). */
  int COMPRESSION_FLAG = 0x80;

  /** Messages refused at decode for a signature without the compression flag (tests/ops). */
  static long uncompressedSignaturesRefused() {
    return VoteDecodeCounters.UNCOMPRESSED_SIGNATURES_REFUSED.get();
  }

  /** The {@code [* vote]} payload of {@code MsgLeiosVotes}, the same at every generation. */
  private static Votes readVotes(DemoCbor r) {
    return readVotes(r, MAX_VOTES);
  }

  /**
   * The frozen W49 {@code MsgLeiosVotes}: {@code [7, [1*16 vote]]} (leiosnotify.cddl) — the batch
   * is non-empty here, while the pre-freeze decoders below keep accepting the empty batch they
   * always decoded.
   */
  private static Votes readVotesW49(DemoCbor r) {
    Votes votes = readVotes(r, MAX_VOTES_W49);
    if (votes.votes().isEmpty()) {
      throw new IllegalStateException("LeiosNotify MsgLeiosVotes carries no votes");
    }
    return votes;
  }

  /** {@link #readVotes(DemoCbor)} with an explicit per-batch cap (0..cap). */
  private static Votes readVotes(DemoCbor r, int maxVotes) {
    long n = requireDeclaredCount(r.readArrayLen(), maxVotes, "LeiosNotify vote");
    List<Vote> votes = new ArrayList<>((int) n);
    for (long i = 0; i < n; i++) {
      long arity = r.readArrayLen();
      if (arity != 3) {
        throw new IllegalStateException(
            "LeiosNotify vote expected array of length 3, got " + arity);
      }
      byte[] rbHash = r.readBytes();
      if (rbHash.length != 32) {
        throw new IllegalStateException(
            "LeiosNotify vote rbHash must be 32 bytes, got " + rbHash.length);
      }
      long rawVoterId = r.readUInt();
      if (rawVoterId < 0 || rawVoterId > 0xFFFFL) {
        throw new IllegalStateException(
            "LeiosNotify vote voterId out of Word16 range: " + rawVoterId);
      }
      byte[] sig = r.readBytes();
      if (sig.length != 48 && !com.zw3rk.bean.crypto.pq.PqSignatures.isSignatureObject(sig)) {
        // Context-free shape (gouroboros common.ValidateLeiosSignature): a 48-byte BLS
        // signature, or a CIP-0206 signature object on a PQ network. Which form the
        // network accepts is the verifier's gate, not the decoder's — a compressed BLS
        // point always has its top bit set, so the two forms cannot be confused.
        throw new IllegalStateException(
            "LeiosNotify vote signature must be 48 bytes or a post-quantum signature object, got "
                + sig.length);
      }
      if (sig.length == 48 && (sig[0] & COMPRESSION_FLAG) == 0) {
        // rc-2026w47 refuses this at decode (mkLeiosSignatureBytes, LeiosDemoTypes.hs:1362-1366,
        // 1398 at d91b35575: "LeiosVote: not a compressed signature"); rc-2026w46 refuses it too,
        // its decodeFixedSized unpacking the point (cardano-base c1e1ed8d7 blsUncompress,
        // BLST_BAD_ENCODING). Both are a decode failure of the whole message, which ends the
        // session; so does this, exactly as the 48-byte length check above does. Only the flag
        // is checked here: a flagged non-point decodes under w47, so bean decodes it too.
        VoteDecodeCounters.UNCOMPRESSED_SIGNATURES_REFUSED.incrementAndGet();
        throw new LeiosVoteUncompressedSignatureException();
      }
      votes.add(new Vote(rbHash, (int) rawVoterId, sig));
    }
    return new Votes(votes);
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
    } catch (CborException | IllegalArgumentException | IllegalStateException malformedHeader) {
      // ZD46: readAnnouncementItem rejects a short hash / out-of-Word32 size with these, which a
      // peer controls just as it controls the CBOR; they are the same malformed-header class.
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
    long fields = h.readArrayHeader(); // header_body field count, or -1 when indefinite
    if (fields < 0) {
      // W41 accepts an indefinite header_body with exactly 10 items (pre-Leios) or 12 (Leios)
      // before the break — mirror that here instead of classifying every indefinite body as
      // pre-Leios.
      for (int i = 0; i < 10; i++) {
        h.skipValue(); // the 10 Praos fields
      }
      if (h.tryReadBreak()) {
        return Announcement.NONE; // an indefinite 10-field pre-Leios header_body
      }
      h.skipValue(); // leios_certified
      Announcement announcement = readAnnouncementItem(h);
      if (!h.tryReadBreak()) {
        throw new CborException("indefinite header_body missing the closing break");
      }
      return announcement;
    }
    if (fields < LEIOS_HEADER_BODY_FIELDS) {
      return Announcement.NONE; // a pre-Leios 10-field header_body announces nothing
    }
    for (int i = 0; i < 11; i++) {
      h.skipValue(); // the 10 Praos fields, then 10 leios_certified
    }
    Announcement announcement = readAnnouncementItem(h);
    for (long i = LEIOS_HEADER_BODY_FIELDS; i < fields; i++) {
      h.skipValue(); // any fields past the 12-field Leios shape
    }
    return announcement;
  }

  /**
   * The {@code leios_announcement} item: nil (nothing announced) or {@code [announced_eb,
   * announced_eb_size]}. A short hash or an out-of-Word32 size is a loud decode fault, not a silent
   * announcement.
   */
  private static Announcement readAnnouncementItem(CborReader h) {
    if (h.peekMajorType() == 7) {
      h.readNull(); // leios_announcement = nil
      return Announcement.NONE;
    }
    h.readArrayHeader(); // [announced_eb, announced_eb_size]
    byte[] ebHash = CborSegments.bytes(h.readByteString());
    if (ebHash.length != 32) {
      throw new IllegalArgumentException("announced ebHash must be 32 bytes, got " + ebHash.length);
    }
    long ebSize = h.readUInt();
    requireWord32EbSize(ebSize);
    return new Announcement(ebHash, ebSize);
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

  /** A {@code MsgLeiosBlockOffer} byte size is a Word32 on the wire. */
  private static long requireWord32EbSize(long size) {
    if (size < 0 || size > 0xFFFF_FFFFL) {
      throw new IllegalStateException("LeiosNotify BlockOffer size out of Word32 range: " + size);
    }
    return size;
  }
}
