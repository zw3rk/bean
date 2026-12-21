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
package com.zw3rk.bean.network.protocols.objectdiffusion;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * The <b>ObjectDiffusion</b> mini-protocol wire type (upstream {@code
 * Ouroboros.Network.Protocol.ObjectDiffusion.Type} / {@code .Codec} in ouroboros-network): a
 * generic pull protocol by which an <em>inbound/client</em> peer (the initiator) collects
 * objects from an <em>outbound/server</em> peer (the responder) by first collecting object ids
 * and then requesting the objects. Peras uses it twice on N2N: {@code PERAS_CERT(16)} with
 * {@code (PerasRoundNo, PerasCert)} and {@code PERAS_VOTE(17)} with {@code (PerasVoteId,
 * PerasVote)}.
 *
 * <p>Wire format (verified against upstream {@code Codec.hs} @ ouroboros-network main; every
 * message is a CBOR array whose first element is the numeric tag):
 *
 * <pre>
 *   [0]                                    MsgInit
 *   [1, blocking::bool, ack::Word16, req::Word16]  MsgRequestObjectIds
 *   [2, *objectId]  (indefinite)           MsgReplyObjectIds
 *   [3, *objectId]  (indefinite)           MsgRequestObjects
 *   [4, *object]    (indefinite)           MsgReplyObjects
 *   [5]                                    MsgDone
 *   [6]                                    MsgServerIdle
 *   [7]                                    MsgAwaitReply
 * </pre>
 *
 * <p>A <em>blocking</em> {@code MsgRequestObjectIds} (used when nothing is unacknowledged)
 * must be answered with a non-empty {@code MsgReplyObjectIds} — possibly preceded by {@code
 * MsgAwaitReply} (the server will reply after waiting) and followed instead by {@code
 * MsgServerIdle} (the wait ended with nothing to reply; agency returns to idle). A
 * non-blocking reply may be empty. Our responder (upstream consensus {@code Outbound.hs}
 * parity) never emits {@code MsgAwaitReply}/{@code MsgServerIdle}: it blocks internally on its
 * pool. Our initiator accepts both, for interop with servers that do emit them.
 *
 * <p>Encoding is strict-upstream: lists are indefinite-length ({@code 0x9F … 0xFF}, upstream
 * {@code encodeListLenIndef}). Decoding accepts definite lists too (Bean's lenient reader);
 * an upstream peer only ever sends indefinite ones.
 *
 * @param <I> the object-identifier type
 * @param <O> the object type
 */
public sealed interface ObjectDiffusion<I, O> {

  /** Pipeline caps: unacknowledged objects, ids per request, objects per request (upstream). */
  record Caps(int maxUnacked, int maxIdsReq, int maxObjsReq) {
    public Caps {
      if (maxUnacked <= 0 || maxIdsReq <= 0 || maxObjsReq <= 0) {
        throw new IllegalArgumentException("ObjectDiffusion caps must be positive");
      }
      if (maxIdsReq > 0xFFFF || maxObjsReq > 0xFFFF || maxUnacked > 0xFFFF) {
        throw new IllegalArgumentException("ObjectDiffusion caps must fit Word16 (ack/req wire)");
      }
    }
  }

  /** {@code [0]} — initial message (inbound → outbound; carries no payload today, upstream
   * tweag#182 will add a resume ticket). */
  record Init<I, O>() implements ObjectDiffusion<I, O> {}

  /**
   * {@code [1, blocking, ack, req]} — acknowledge {@code ack} previously announced ids and
   * request up to {@code req} new ids. Blocking iff nothing remains unacknowledged.
   */
  record RequestObjectIds<I, O>(boolean blocking, int ack, int req)
      implements ObjectDiffusion<I, O> {
    public RequestObjectIds {
      if (ack < 0 || ack > 0xFFFF || req < 0 || req > 0xFFFF) {
        throw new IllegalArgumentException("ack/req must be Word16");
      }
    }
  }

  /** {@code [2, *ids]} — reply to a {@code RequestObjectIds}; non-empty iff the request blocked. */
  record ReplyObjectIds<I, O>(List<I> ids) implements ObjectDiffusion<I, O> {
    public ReplyObjectIds {
      ids = List.copyOf(Objects.requireNonNull(ids, "ids"));
    }
  }

  /** {@code [3, *ids]} — request the named (announced, outstanding) objects. */
  record RequestObjects<I, O>(List<I> ids) implements ObjectDiffusion<I, O> {
    public RequestObjects {
      ids = List.copyOf(Objects.requireNonNull(ids, "ids"));
    }
  }

  /** {@code [4, *objects]} — reply to a {@code RequestObjects}. */
  record ReplyObjects<I, O>(List<O> objects) implements ObjectDiffusion<I, O> {
    public ReplyObjects {
      objects = List.copyOf(Objects.requireNonNull(objects, "objects"));
    }
  }

  /** {@code [5]} — inbound ends the protocol from idle. */
  record Done<I, O>() implements ObjectDiffusion<I, O> {}

  /** {@code [6]} — after {@code MsgAwaitReply}, the server goes idle without replying. */
  record ServerIdle<I, O>() implements ObjectDiffusion<I, O> {}

  /** {@code [7]} — blocking reply pending: the server is waiting for fresh objects. */
  record AwaitReply<I, O>() implements ObjectDiffusion<I, O> {}

  /** Encodes ids to a CBOR writer (the upstream {@code enc} half of the typed codec). */
  @FunctionalInterface
  interface IdEncoder<I> {
    void encode(CborWriter w, I id);
  }

  /** Decodes one id from a CBOR reader (the upstream {@code dec} half). */
  @FunctionalInterface
  interface IdDecoder<I> {
    I decode(CborReader r);
  }

  /** Encodes objects to a CBOR writer. */
  @FunctionalInterface
  interface ObjectEncoder<O> {
    void encode(CborWriter w, O object);
  }

  /** Decodes one object from a CBOR reader. */
  @FunctionalInterface
  interface ObjectDecoder<O> {
    O decode(CborReader r);
  }

  /** The typed CBOR codec ({@code codecObjectDiffusion}), parameterized over id/object codecs. */
  final class Codec<I, O> {
    private final IdEncoder<I> encId;
    private final IdDecoder<I> decId;
    private final ObjectEncoder<O> encObj;
    private final ObjectDecoder<O> decObj;

    /** Sanity bound on one decoded list (any honest list is bounded by caps and the frame cap). */
    private static final int MAX_LIST = 100_000;

    public Codec(IdEncoder<I> encId, IdDecoder<I> decId, ObjectEncoder<O> encObj, ObjectDecoder<O> decObj) {
      this.encId = Objects.requireNonNull(encId, "encId");
      this.decId = Objects.requireNonNull(decId, "decId");
      this.encObj = Objects.requireNonNull(encObj, "encObj");
      this.decObj = Objects.requireNonNull(decObj, "decObj");
    }

    public byte[] encode(ObjectDiffusion<I, O> message) {
      CborWriter w = new CborWriter(64);
      if (message instanceof Init) {
        w.writeArrayHeader(1).writeUInt(0);
      } else if (message instanceof RequestObjectIds<I, O> m) {
        w.writeArrayHeader(4).writeUInt(1).writeBool(m.blocking()).writeUInt(m.ack()).writeUInt(m.req());
      } else if (message instanceof ReplyObjectIds<I, O> m) {
        w.writeArrayHeader(2).writeUInt(2);
        w.beginIndefiniteArray();
        for (I id : m.ids()) {
          encId.encode(w, id);
        }
        w.writeBreak();
      } else if (message instanceof RequestObjects<I, O> m) {
        w.writeArrayHeader(2).writeUInt(3);
        w.beginIndefiniteArray();
        for (I id : m.ids()) {
          encId.encode(w, id);
        }
        w.writeBreak();
      } else if (message instanceof ReplyObjects<I, O> m) {
        w.writeArrayHeader(2).writeUInt(4);
        w.beginIndefiniteArray();
        for (O object : m.objects()) {
          encObj.encode(w, object);
        }
        w.writeBreak();
      } else if (message instanceof Done) {
        w.writeArrayHeader(1).writeUInt(5);
      } else if (message instanceof ServerIdle) {
        w.writeArrayHeader(1).writeUInt(6);
      } else if (message instanceof AwaitReply) {
        w.writeArrayHeader(1).writeUInt(7);
      } else {
        throw new IllegalArgumentException("unknown ObjectDiffusion message: " + message);
      }
      return w.toByteArray();
    }

    /** Decode one message from {@code r} (stateless: reply blocking-ness is driver state). */
    public ObjectDiffusion<I, O> decode(CborReader r) {
      long arity = r.readArrayHeader();
      long tagRaw = r.readUInt();
      if (Long.compareUnsigned(tagRaw, 7L) > 0) {
        throw new ProtocolException(
            "codecObjectDiffusion: unknown message tag " + Long.toUnsignedString(tagRaw));
      }
      int tag = (int) tagRaw;
      return switch (tag) {
        case 0 -> {
          requireArity(arity, 1, "MsgInit");
          yield new Init<>();
        }
        case 1 -> {
          requireArity(arity, 4, "MsgRequestObjectIds");
          boolean blocking = r.readBool();
          int ack = readWord16(r, "NumObjectIdsAck");
          int req = readWord16(r, "NumObjectIdsReq");
          yield new RequestObjectIds<>(blocking, ack, req);
        }
        case 2 -> {
          requireArity(arity, 2, "MsgReplyObjectIds");
          yield new ReplyObjectIds<>(readIdList(r));
        }
        case 3 -> {
          requireArity(arity, 2, "MsgRequestObjects");
          yield new RequestObjects<>(readIdList(r));
        }
        case 4 -> {
          requireArity(arity, 2, "MsgReplyObjects");
          yield new ReplyObjects<>(readObjectList(r));
        }
        case 5 -> {
          requireArity(arity, 1, "MsgDone");
          yield new Done<>();
        }
        case 6 -> {
          requireArity(arity, 1, "MsgServerIdle");
          yield new ServerIdle<>();
        }
        case 7 -> {
          requireArity(arity, 1, "MsgAwaitReply");
          yield new AwaitReply<>();
        }
        default -> throw new ProtocolException("codecObjectDiffusion: unknown tag " + tag);
      };
    }

    private void requireArity(long arity, long expected, String what) {
      if (arity != expected) {
        throw new ProtocolException(
            "codecObjectDiffusion: "
                + what
                + " expected array of length "
                + expected
                + ", got "
                + (arity < 0 ? "an indefinite-length array" : arity));
      }
    }

    private int readWord16(CborReader r, String what) {
      long v = r.readUInt();
      if (v < 0 || v > 0xFFFF) {
        throw new CborException(what + ": value out of Word16 range: " + Long.toUnsignedString(v));
      }
      return (int) v;
    }

    private List<I> readIdList(CborReader r) {
      long header = r.readArrayHeader();
      List<I> out = new ArrayList<>();
      if (header >= 0) {
        if (header > MAX_LIST) {
          throw new ProtocolException("codecObjectDiffusion: id list too large: " + header);
        }
        for (long i = 0; i < header; i++) {
          out.add(decId.decode(r));
        }
        return out;
      }
      while (!r.tryReadBreak()) {
        if (out.size() >= MAX_LIST) {
          throw new ProtocolException("codecObjectDiffusion: id list too large");
        }
        out.add(decId.decode(r));
      }
      return out;
    }

    private List<O> readObjectList(CborReader r) {
      long header = r.readArrayHeader();
      List<O> out = new ArrayList<>();
      if (header >= 0) {
        if (header > MAX_LIST) {
          throw new ProtocolException("codecObjectDiffusion: object list too large: " + header);
        }
        for (long i = 0; i < header; i++) {
          out.add(decObj.decode(r));
        }
        return out;
      }
      while (!r.tryReadBreak()) {
        if (out.size() >= MAX_LIST) {
          throw new ProtocolException("codecObjectDiffusion: object list too large");
        }
        out.add(decObj.decode(r));
      }
      return out;
    }
  }
}
