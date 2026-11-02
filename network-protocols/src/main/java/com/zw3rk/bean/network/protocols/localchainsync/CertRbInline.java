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
package com.zw3rk.bean.network.protocols.localchainsync;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * What the N2C LocalChainSync server sends for one stored block: a certifying ranking block
 * (CertRB) with the transactions of the EB it certifies, every other block as stored.
 *
 * <h2>Upstream rule (rc-2026w44)</h2>
 *
 * ouroboros-consensus {@code 2416493b}, {@code
 * ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/MiniProtocol/ChainSync/Server.hs}:
 *
 * <ul>
 *   <li>{@code :204-205}: a block whose header does not say {@code block_body_contains_leios_cert}
 *       ({@code headerContainsLeiosCert}, {@code Shelley/Protocol/Praos.hs:230}; {@code False} for
 *       every pre-Dijkstra era, {@code Cardano/Block.hs:1646-1648}) is sent as stored.
 *   <li>{@code :207}: the EB is the one the block <em>before</em> the CertRB announced ({@code
 *       prevAnnVar}, kept across rollbacks and intersections at {@code :157-178}); none → {@code
 *       NoAnnouncement}.
 *   <li>{@code :208}: the stored CertRB is decoded; failure → {@code Undecodable}.
 *   <li>{@code :209-211}: the EB's transactions come from the LeiosDB ({@code resolveLeiosClosure},
 *       {@code Shelley/Ledger/Leios.hs:167-177}: each stored tx is decoded with {@code
 *       deserializeTxForLeios}); missing or undecodable → {@code EbTxsUnavailable}.
 *   <li>{@code :212}: {@code inlineLeiosClosure} replaces the body's transaction list with the
 *       closure ({@code Shelley/Ledger/Leios.hs:254-261}: {@code txSeqBlockBodyL .~}) and the block
 *       is re-encoded with {@code encodeDisk}.
 * </ul>
 *
 * Inlining applies on every N2C version: {@code mkHandlers} installs {@code chainSyncBlocksServer}
 * without consulting the negotiated version ({@code
 * ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Network/NodeToClient.hs:143-147,
 * 452-462}). There is no flag on the wire: a client sees a body with both transactions and a
 * certificate, whose hash no longer matches the header's {@code block_body_hash}.
 *
 * <h2>The bytes</h2>
 *
 * The re-encoding is fixed by the pinned ledger (cardano-ledger {@code 9df9f98c}):
 *
 * <pre>
 *   [8, [header, [txs, leios_cert / nil, peras_cert / nil]]]
 * </pre>
 *
 * <ul>
 *   <li>{@code [8, block]}: {@code prependTag 8} ({@code Cardano/Node.hs:173, 258-264}).
 *   <li>{@code [header, body]}: {@code Dijkstra/Block.hs:27-29}; the header is memoised and written
 *       verbatim ({@code cardano-protocol Leios/BlockHeader.hs:239, 346}).
 *   <li>body: {@code encodeListLen 3}, then {@code encodeFoldableEncoder toCBORForBlockInclusion
 *       txs}, which is a definite array for up to 23 transactions and an indefinite one ({@code 9f
 *       … ff}) above ({@code Dijkstra/BlockBody/Internal.hs:184-189}; {@code lengthThreshold = 23},
 *       {@code cardano-ledger-binary Encoding/Encoder.hs:363-366, 433-443}). The lens setter
 *       re-memoises the whole body ({@code :119}), so the certificate is re-encoded too: {@code
 *       [signers, signature]} as two definite byte strings ({@code EncCBOR.hs:477-485}); a Peras
 *       certificate is one definite byte string.
 *   <li>each transaction: {@code [body, wits, aux / nil, is_valid]} ({@code Dijkstra/Tx.hs:527-533}
 *       {@code toCBORForBlockInclusion}): body, witnesses and auxiliary data are memoised
 *       (verbatim), the list header and the flag are written fresh. The LeiosDB keeps a tx in
 *       exactly this format ({@code LeiosDemoTypes.hs:1234-1246} {@code serializeTxForLeios}); so
 *       does bean's {@code eb-txs} store, which holds the bytes an EB reference hashes.
 * </ul>
 *
 * For a well-formed (canonical) stored block and closure this is the stored header, the closure
 * bytes and the certificate bytes spliced verbatim; the fresh list headers make it exact for a
 * non-canonical framing too.
 *
 * <p><b>Not reproduced</b>: upstream decodes every field fully (tx bodies, witness sets, BLS
 * points, the signer bitfield bound). bean checks the structure only: a CertRB bean adopted has
 * passed its own validation, and a closure it holds is hash-checked against the EB.
 */
public final class CertRbInline {

  private CertRbInline() {}

  /** An EB announcement: the announcing block's slot and the EB hash. */
  public record Announcement(long slot, byte[] ebHash) {
    public Announcement {
      ebHash = ebHash.clone();
    }

    @Override
    public byte[] ebHash() {
      return ebHash.clone();
    }
  }

  /** Where the server finds a CertRB's certified EB and its transactions. */
  public interface ClosureSource {

    /**
     * The EB the stored block {@code blockHash} announced, or empty when that block is not stored,
     * not a Dijkstra block, or announced nothing. Asked with a CertRB's {@code prev_hash}.
     */
    Optional<Announcement> announcementOf(byte[] blockHash);

    /**
     * The transactions of the EB {@code ebHash} announced at {@code slot}, in reference order, each
     * in the block format {@code [body, wits, aux / nil, is_valid]}; empty when not held.
     *
     * <p>{@code certRb} is the CertRB being served. A source may wait (bounded) until its node has
     * finished adopting that block before it answers empty: upstream serves only adopted blocks,
     * and adopts a CertRB only with its closure. The caller is a ChainSync responder that has
     * agency, so a wait delays the reply and breaks no protocol rule.
     */
    Optional<List<byte[]>> closure(long slot, byte[] ebHash, Point certRb);

    /**
     * As above, for a source that waits: {@code clientPresent} says whether the client is still
     * connected. While waiting a source may also throw {@link ClientLeft} (the client went: end
     * quietly), {@link CertRbWithdrawn} (the CertRB left the chain: answer again) or {@link
     * CertRbWithoutEbTxs} with a bean-only reason ({@code TIMED_OUT}, {@code INTERRUPTED}).
     */
    default Optional<List<byte[]>> closure(
        long slot, byte[] ebHash, Point certRb, java.util.function.BooleanSupplier clientPresent) {
      return closure(slot, ebHash, certRb);
    }

    /** Knows no announcement: every CertRB ends the connection. */
    ClosureSource NONE =
        new ClosureSource() {
          @Override
          public Optional<Announcement> announcementOf(byte[] blockHash) {
            return Optional.empty();
          }

          @Override
          public Optional<List<byte[]>> closure(long slot, byte[] ebHash, Point certRb) {
            return Optional.empty();
          }
        };
  }

  /** Told what the server did with each CertRB; must not throw. */
  public interface ServeObserver {

    /** A CertRB went out inlined: {@code nanos} to build it, {@code bytes} served. */
    default void served(Point point, long nanos, int bytes) {}

    /** A CertRB could not be sent with its EB's transactions; the connection ends. */
    default void ended(CertRbWithoutEbTxs failure) {}

    /** Records nothing. */
    ServeObserver NONE = new ServeObserver() {};
  }

  /** The Dijkstra arm of the {@code cardanoBlock} union ({@code prependTag 8}). */
  private static final int DIJKSTRA_ARM = BlockView.DIJKSTRA_BLOCK;

  /** {@code lengthThreshold} of {@code encodeFoldableEncoder}: definite up to here. */
  static final int DEFINITE_TX_LIST_MAX = 23;

  /**
   * The bytes to send for the stored bare block {@code storedBlock} at {@code point}: a CertRB with
   * its EB's transactions inlined, anything else as stored (through the #199 body-framing healer,
   * {@link BlockView#canonicalBareBlock}, exactly as before).
   *
   * <p>A block whose era wrapper or header bean cannot read is sent as stored: nothing says it is a
   * CertRB. (Upstream reads the header through the ChainDB, which never fails for a stored block.)
   *
   * @throws CertRbWithoutEbTxs when the block is a CertRB and its EB's transactions cannot be added
   */
  public static byte[] forServe(byte[] storedBlock, Point point, ClosureSource source) {
    return forServe(storedBlock, point, source, ServeObserver.NONE, () -> true);
  }

  /**
   * As above, telling {@code observer} about each CertRB sent inlined; {@code clientPresent} is
   * handed to a waiting source.
   */
  public static byte[] forServe(
      byte[] storedBlock,
      Point point,
      ClosureSource source,
      ServeObserver observer,
      java.util.function.BooleanSupplier clientPresent) {
    long startNanos = System.nanoTime();
    Parsed parsed = parseHeader(storedBlock);
    if (parsed == null || !parsed.header().leiosCertified()) {
      return BlockView.canonicalBareBlock(storedBlock);
    }
    // The order of upstream's checks: announcement, decode, closure (Server.hs:207-211).
    byte[] prevHash = parsed.header().prevHash();
    Announcement announced =
        (prevHash == null || prevHash.length == 0
                ? Optional.<Announcement>empty()
                : source.announcementOf(prevHash))
            .orElseThrow(
                () ->
                    new CertRbWithoutEbTxs(
                        point,
                        CertRbWithoutEbTxs.Reason.NO_ANNOUNCEMENT,
                        "the block before it announced no EB"));
    Body body;
    try {
      body = readBody(parsed);
    } catch (RuntimeException undecodable) {
      throw new CertRbWithoutEbTxs(
          point, CertRbWithoutEbTxs.Reason.UNDECODABLE, String.valueOf(undecodable.getMessage()));
    }
    List<byte[]> closure =
        source
            .closure(announced.slot(), announced.ebHash(), point, clientPresent)
            .orElseThrow(
                () ->
                    new CertRbWithoutEbTxs(
                        point,
                        CertRbWithoutEbTxs.Reason.EB_TXS_UNAVAILABLE,
                        "EB "
                            + shortHex(announced.ebHash())
                            + " announced at slot "
                            + announced.slot()
                            + " is not held"));
    List<byte[]> txs = new ArrayList<>(closure.size());
    long txBytes = 0;
    for (int i = 0; i < closure.size(); i++) {
      byte[] tx;
      try {
        tx = blockTx(closure.get(i));
      } catch (RuntimeException undecodable) {
        throw new CertRbWithoutEbTxs(
            point,
            CertRbWithoutEbTxs.Reason.EB_TXS_UNAVAILABLE,
            "tx " + i + " of EB " + shortHex(announced.ebHash()) + ": " + undecodable.getMessage());
      }
      txs.add(tx);
      txBytes += tx.length;
    }
    byte[] served = encode(parsed.headerBytes(), txs, txBytes, body);
    observer.served(point, System.nanoTime() - startNanos, served.length);
    return served;
  }

  /** The stored block's header, and the reader positioned at the body. */
  private record Parsed(
      PraosHeaderCodec.Header header,
      byte[] headerBytes,
      CborReader reader,
      long outerLength,
      long blockLength) {}

  /** The certificate and Peras fields of a decoded body, re-encoded; {@code null} for nil. */
  private record Body(byte[] leiosCert, byte[] perasCert) {}

  /** {@code null} unless {@code block} is a Dijkstra block whose header bean reads. */
  private static Parsed parseHeader(byte[] block) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(block));
      if (r.peekMajorType() == 6) { // an optional tag-24 wrapper (Serialised form)
        r = new CborReader(r.readCborInCbor());
      }
      long outer = r.readArrayHeader();
      if (outer != 2 && outer != -1) {
        return null;
      }
      if (r.peekMajorType() != 0 || r.readUInt() != DIJKSTRA_ARM) {
        return null; // pre-Dijkstra: headerContainsLeiosCert is False (Cardano/Block.hs:1646-1648)
      }
      long blockLength = r.readArrayHeader();
      PraosHeaderCodec.Header header = PraosHeaderCodec.readForSummary(r, BlockHeader.DIJKSTRA_ERA);
      return new Parsed(header, header.headerBytes(), r, outer, blockLength);
    } catch (RuntimeException unreadable) {
      return null;
    }
  }

  /**
   * Decode the rest of a CertRB as {@code decodeDisk} does: {@code [header, body]} ({@code
   * Dijkstra/Block.hs:38-42}), {@code body = [txs, leios_cert / nil, peras_cert / nil]} ({@code
   * Dijkstra/BlockBody/Internal.hs:200-208}), definite or indefinite records with exactly those
   * items, nothing after the block. The stored transactions are discarded: the setter replaces
   * them.
   */
  private static Body readBody(Parsed parsed) {
    CborReader r = parsed.reader();
    if (parsed.blockLength() != 2 && parsed.blockLength() != -1) {
      throw new IllegalArgumentException(
          "a Dijkstra block is [header, block_body]; this one has "
              + parsed.blockLength()
              + " elements");
    }
    long fields = r.readArrayHeader();
    if (fields != 3 && fields != -1) {
      throw new IllegalArgumentException(
          "block_body must be [txs, leios_cert / nil, peras_cert / nil], got "
              + fields
              + " fields");
    }
    if (r.peekMajorType() != 4) {
      throw new IllegalArgumentException("block_body transactions must be an array");
    }
    r.skipValue();
    byte[] leiosCert = null;
    if (isNull(r)) {
      r.readNull();
    } else {
      leiosCert = leiosCert(r);
    }
    byte[] perasCert = null;
    if (isNull(r)) {
      r.readNull();
    } else {
      perasCert = new CborWriter().writeBytes(r.readByteString()).toByteArray();
    }
    requireEnd(r, fields, "block_body");
    requireEnd(r, parsed.blockLength(), "block");
    requireEnd(r, parsed.outerLength(), "era wrapper");
    if (r.hasRemaining()) {
      throw new IllegalArgumentException("trailing bytes after the block");
    }
    return new Body(leiosCert, perasCert);
  }

  /** {@code LeiosCert}: {@code [signers, signature]}, re-encoded as {@code EncCBOR} writes it. */
  private static byte[] leiosCert(CborReader r) {
    long n = r.readArrayHeader();
    if (n != 2 && n != -1) {
      throw new IllegalArgumentException("leios_cert must be [signers, signature], got " + n);
    }
    MemorySegment signers = r.readByteString();
    MemorySegment signature = r.readByteString();
    requireEnd(r, n, "leios_cert");
    return new CborWriter()
        .writeArrayHeader(2)
        .writeBytes(signers)
        .writeBytes(signature)
        .toByteArray();
  }

  /**
   * One closure tx in the block format {@code [body, wits, aux / nil, is_valid]} ({@code
   * decodeDijkstraTopTxInBlock}, {@code Dijkstra/Tx.hs:175-182}), re-encoded with {@code
   * toCBORForBlockInclusion}: the three components verbatim, a fresh list header and flag.
   */
  static byte[] blockTx(byte[] stored) {
    CborReader r = new CborReader(MemorySegment.ofArray(stored));
    long n = r.readArrayHeader();
    if (n != 4 && n != -1) {
      throw new IllegalArgumentException(
          "a closure tx must be [body, wits, aux / nil, is_valid], got " + n + " elements");
    }
    byte[] body = item(r, 5, "transaction_body");
    byte[] wits = item(r, 5, "transaction_witness_set");
    byte[] aux;
    if (isNull(r)) {
      r.readNull();
      aux = null;
    } else {
      long start = r.position();
      r.skipValue();
      aux = r.copyBytes(start, r.position());
    }
    boolean valid = r.readBool();
    requireEnd(r, n, "closure tx");
    if (r.hasRemaining()) {
      throw new IllegalArgumentException("trailing bytes after the closure tx");
    }
    CborWriter w = new CborWriter(stored.length + 4);
    w.writeArrayHeader(4).writeEncoded(body).writeEncoded(wits);
    if (aux == null) {
      w.writeNull();
    } else {
      w.writeEncoded(aux);
    }
    return w.writeBool(valid).toByteArray();
  }

  private static byte[] item(CborReader r, int majorType, String what) {
    if (r.peekMajorType() != majorType) {
      throw new IllegalArgumentException(what + " has CBOR major type " + r.peekMajorType());
    }
    long start = r.position();
    r.skipValue();
    return r.copyBytes(start, r.position());
  }

  /** {@code [8, [header, [txs, leios_cert / nil, peras_cert / nil]]]}, see the class doc. */
  private static byte[] encode(byte[] header, List<byte[]> txs, long txBytes, Body body) {
    int certBytes =
        (body.leiosCert() == null ? 1 : body.leiosCert().length)
            + (body.perasCert() == null ? 1 : body.perasCert().length);
    // A served block is bounded by the N2C message cap (16 MiB), so the sum fits an int.
    CborWriter w = new CborWriter(Math.toIntExact(header.length + txBytes + certBytes + 32));
    w.writeArrayHeader(2).writeUInt(DIJKSTRA_ARM);
    w.writeArrayHeader(2).writeEncoded(header);
    w.writeArrayHeader(3);
    boolean definite = txs.size() <= DEFINITE_TX_LIST_MAX;
    if (definite) {
      w.writeArrayHeader(txs.size());
    } else {
      w.beginIndefiniteArray();
    }
    for (byte[] tx : txs) {
      w.writeEncoded(tx);
    }
    if (!definite) {
      w.writeBreak();
    }
    writeOrNull(w, body.leiosCert());
    writeOrNull(w, body.perasCert());
    return w.toByteArray();
  }

  private static void writeOrNull(CborWriter w, byte[] encoded) {
    if (encoded == null) {
      w.writeNull();
    } else {
      w.writeEncoded(encoded);
    }
  }

  private static boolean isNull(CborReader r) {
    return r.peekMajorType() == 7 && peekByte(r) == 0xF6;
  }

  private static int peekByte(CborReader r) {
    long at = r.position();
    byte[] one = r.copyBytes(at, at + 1);
    return one[0] & 0xFF;
  }

  /** An indefinite record ends with a break; a definite one has nothing to read. */
  private static void requireEnd(CborReader r, long length, String what) {
    if (length < 0 && !r.tryReadBreak()) {
      throw new IllegalArgumentException(what + ": excess terms in an indefinite array");
    }
  }

  private static String shortHex(byte[] b) {
    String h = java.util.HexFormat.of().formatHex(b);
    return h.substring(0, Math.min(16, h.length()));
  }
}
