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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.util.Objects;

/**
 * Codec for the bean-custom <b>trusted block-push</b> mini-protocol (id {@code
 * MiniProtocolId.RELAY_BLOCK_PUSH} = 0x5250, SW-2 / #172). It runs ONLY on the authenticated
 * producer&harr;relay duplex (both ends are bean; the relay has already verified the dialer with
 * the {@link RelayAuth} challenge), so it adds no trust root — the relay trusts a pushed block
 * exactly as it trusts a pulled one (it is canonical by construction: bean forged it).
 *
 * <p>Wire (all CBOR, mirroring the {@code KeepAlive} shape):
 *
 * <pre>
 *   msgPushBlock = [0, header:bstr, block:bstr]   ; producer → relay (initiator has agency)
 *   msgAck       = [1, accepted:bool]             ; relay → producer (responder replies)
 *   msgDone      = [2]                            ; producer → relay (graceful end)
 * </pre>
 *
 * <p>{@code header} is the era-wrapped {@code ns8Header} (the ChainSync {@code RollForward} bytes)
 * and {@code block} is the {@code cardanoBlock} union arm (the tag-24-<em>unwrapped</em> BlockFetch
 * body) — <b>exactly the two byte strings the ChainDB stored</b> and the {@link
 * com.zw3rk.bean.network.protocols.PendingHeaderBuffer} publishes at forge-time (#169). The
 * relay re-derives {@code (blockNo, slot, hash, prevHash)} by decoding the header itself (as the
 * pull path does via {@code BlockHeader.decode}), so a pushed block is byte-identical to the pulled
 * one by construction and no sender-supplied metadata is trusted.
 *
 * <p>{@code accepted} is the relay's {@code addBlock} verdict: {@code true} when the pushed block
 * linked the served tip (ingested + fannable), {@code false} when it did not (the relay was behind
 * — its normal {@code RollForward}-driven follow is the correctness backstop that closes the gap).
 */
public final class RelayBlockPush {

  private RelayBlockPush() {}

  /** An inbound message the relay's push responder handles: a pushed block, or a graceful done. */
  public sealed interface Request permits Request.Push, Request.Done {
    /**
     * A forged block pushed by the producer: {@code header} = ns8Header, {@code block} = union arm.
     */
    record Push(byte[] header, byte[] block) implements Request {
      public Push {
        // Defensively copy — these become the window's long-lived, verbatim-served bytes, so a
        // caller must not be able to mutate them after construction.
        header = header.clone();
        block = block.clone();
      }

      @Override
      public byte[] header() {
        return header.clone();
      }

      @Override
      public byte[] block() {
        return block.clone();
      }
    }

    /** The producer is done pushing on this connection (drop the responder cleanly). */
    record Done() implements Request {}
  }

  // ---- encode (producer initiator) --------------------------------------------------------------

  /**
   * Encode {@code msgPushBlock} — a forged block's ns8Header + cardanoBlock union-arm bytes, framed
   * in a single allocation (array(3), tag 0, two byte strings) instead of through a writer.
   */
  public static byte[] pushBlock(byte[] ns8Header, byte[] cardanoBlock) {
    Objects.requireNonNull(ns8Header, "ns8Header");
    Objects.requireNonNull(cardanoBlock, "cardanoBlock");
    int total =
        2
            + bstrHeadLen(ns8Header.length)
            + ns8Header.length
            + bstrHeadLen(cardanoBlock.length)
            + cardanoBlock.length;
    byte[] out = new byte[total];
    out[0] = (byte) 0x83; // array(3)
    out[1] = 0x00; // TAG_PUSH_BLOCK = 0
    int pos = writeBstr(out, 2, ns8Header);
    writeBstr(out, pos, cardanoBlock);
    return out;
  }

  /** The definite byte-string head length for a payload of {@code len} bytes. */
  private static int bstrHeadLen(int len) {
    if (len < 24) return 1;
    if (len <= 0xFF) return 2;
    if (len <= 0xFFFF) return 3;
    return 5;
  }

  /** Write a definite byte string at {@code pos}, returning the position past it. */
  private static int writeBstr(byte[] out, int pos, byte[] payload) {
    int len = payload.length;
    if (len < 24) {
      out[pos++] = (byte) (0x40 | len);
    } else if (len <= 0xFF) {
      out[pos++] = 0x58;
      out[pos++] = (byte) len;
    } else if (len <= 0xFFFF) {
      out[pos++] = 0x59;
      out[pos++] = (byte) (len >>> 8);
      out[pos++] = (byte) len;
    } else {
      out[pos++] = 0x5A;
      out[pos++] = (byte) (len >>> 24);
      out[pos++] = (byte) (len >>> 16);
      out[pos++] = (byte) (len >>> 8);
      out[pos++] = (byte) len;
    }
    System.arraycopy(payload, 0, out, pos, len);
    return pos + len;
  }

  /** Encode {@code msgDone}. */
  public static byte[] done() {
    return new CborWriter().writeArrayHeader(1).writeUInt(2).toByteArray();
  }

  // ---- encode (relay responder) -----------------------------------------------------------------

  /**
   * Encode {@code msgAck(accepted)} — the relay's {@code addBlock} verdict for the pushed block.
   */
  public static byte[] ack(boolean accepted) {
    return new CborWriter().writeArrayHeader(2).writeUInt(1).writeBool(accepted).toByteArray();
  }

  // ---- decode -----------------------------------------------------------------------------------

  /** Decode a {@code msgPushBlock} / {@code msgDone} — the relay responder's inbound. */
  public static Request decodeRequest(CborReader r) {
    long n = r.readArrayHeader();
    long tag = r.readUInt();
    // NET30-1: compare the full 64-bit tag: a bare (int) narrowing aliases 2^32 + 0 to Push and
    // 2^32 + 2 to Done (unlike decodeAck, which already compares the full long).
    if (Long.compareUnsigned(tag, 2L) > 0) {
      throw new ProtocolException(
          "unexpected RelayBlockPush request tag " + Long.toUnsignedString(tag));
    }
    return switch ((int) tag) {
      case 0 -> {
        if (n != 3) {
          throw new ProtocolException("MsgPushBlock expected arity 3, got " + n);
        }
        byte[] header = CborSegments.bytes(r.readByteString());
        byte[] block = CborSegments.bytes(r.readByteString());
        yield new Request.Push(header, block);
      }
      case 2 -> {
        if (n != 1) {
          throw new ProtocolException("MsgDone expected arity 1, got " + n);
        }
        yield new Request.Done();
      }
      default -> throw new ProtocolException("unexpected RelayBlockPush request tag " + tag);
    };
  }

  /**
   * Decode a {@code msgAck} and return the relay's {@code accepted} verdict — the initiator's
   * inbound.
   */
  public static boolean decodeAck(CborReader r) {
    long n = r.readArrayHeader();
    long tag = r.readUInt();
    if (tag != 1) {
      throw new ProtocolException("expected RelayBlockPush ack (tag 1) but got tag " + tag);
    }
    if (n != 2) {
      throw new ProtocolException("MsgAck expected arity 2, got " + n);
    }
    return r.readBool();
  }

  /**
   * Whether the trusted block-push fast path is enabled — the default-OFF SW-2 flag. Read from the
   * {@code bean.relay.blockPush} system property (or the {@code BEAN_RELAY_BLOCK_PUSH} env var);
   * default {@code false}, so the producer&harr;relay duplex behaves byte-for-byte as the pure pull
   * path unless explicitly switched on (both ends flip together — the lockstep-deploy discipline).
   */
  public static boolean enabled() {
    if (Boolean.getBoolean("bean.relay.blockPush")) {
      return true;
    }
    String env = System.getenv("BEAN_RELAY_BLOCK_PUSH");
    return env != null && env.equalsIgnoreCase("true");
  }
}
