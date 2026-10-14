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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Iterative decoder for {@link NativeScript} (CBOR-DEPTH). The Conway {@code native_script} grammar
 * is mutually recursive — {@code script_all}/{@code script_any}/{@code script_n_of_k} carry a list
 * of sub-scripts — and cardano-ledger imposes <em>no</em> depth limit on it (only {@code maxTxSize}
 * bounds a script's size). A straightforward recursive decoder blows the JVM stack on a hostile
 * deeply-nested script that still fits within a transaction; the resulting {@link
 * StackOverflowError} is an {@link Error}, so it escapes the {@code catch (RuntimeException)}
 * guards in the mempool and the block follower and can take the node down.
 *
 * <p>This decoder builds the tree with an explicit work-stack instead, so nesting depth is bounded
 * by the heap (and ultimately the input size / the {@code CborReader} depth backstop), never the
 * call stack. A sub-script list is a plain list: a CBOR tag before it, the set tag {@code 258}
 * included, is refused ({@code listHeader}). The {@code n_of_k} threshold is decoded as a
 * <em>signed 64-bit</em> {@code int64} (conway.cddl {@code n : int64}; cardano-ledger {@code
 * RequireMOf !Int} via {@code decodeInt}) and carried verbatim: a threshold above the sub-script
 * count is <em>not</em> rejected here — that would be reject-valid, because a nested outer {@code
 * M-of-N} may still be satisfied by a sibling — but left for {@link NativeScript#satisfied} to find
 * unsatisfiable, exactly as cardano-ledger {@code evalTimelock} does.
 */
final class NativeScriptDecoder {

  private NativeScriptDecoder() {}

  // Frame kinds: the synthetic root that captures the single top-level script, and the three
  // container scripts that accumulate a child list.
  private static final int ROOT = 0;
  private static final int ALL = 1;
  private static final int ANY = 2;
  private static final int MOF = 3;

  /** A partially-built container awaiting more sub-scripts. */
  private static final class Frame {
    final int kind;
    final long required; // n_of_k threshold (MOF only) — signed int64, carried verbatim
    long remaining; // sub-scripts still to read; -1 = indefinite (read until break)
    final boolean
        headIndefinite; // the script's own [tag, ...] array is indefinite: its break is due
    final List<NativeScript> children = new ArrayList<>();

    Frame(int kind, long required, long remaining, boolean headIndefinite) {
      this.kind = kind;
      this.required = required;
      this.remaining = remaining;
      this.headIndefinite = headIndefinite;
    }
  }

  /**
   * Decode one native script from a reader positioned at its {@code [tag, ...]} array. A key hash
   * of any length is read as it stands: this is the reader for stored scripts, which are read
   * without gating, and for reference scripts, whose content the transaction-part walk has already
   * checked.
   */
  static NativeScript decode(CborReader r) {
    return decode(r, false);
  }

  /**
   * As {@link #decode(CborReader)}, for a script that arrives on the wire in a witness set: every
   * {@code script_pubkey} key hash must be exactly 28 bytes ({@code Allegra/Scripts.hs:236-245}
   * reads a {@code KeyHash}, a {@code PackedBytes 28}: {@code DecCBOR.hs:547-553} at {@code
   * a8202cd7f3}; the same at {@code d93c6546}), else {@link TxFieldRefused}.
   */
  static NativeScript decodeChecked(CborReader r) {
    return decode(r, true, false);
  }

  /** The first decoder version whose native scripts carry {@code script_require_guard} (T14). */
  private static final int DIJKSTRA_DECODER_VERSION = 12;

  /**
   * {@link #decodeChecked(CborReader)} at {@code decoderVersion}. From the Dijkstra decoder version
   * a {@code script_require_guard = (6, credential)} arm is read as {@link
   * NativeScript.RequireGuard} ({@code DijkstraNativeScriptRaw}, cardano-ledger {@code a8202cd7f3},
   * {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Scripts.hs:292-315}, tag 6 at {@code
   * :312-314}; {@code d93c6546} the same; {@code cardano-ledger-conway-1.22.1.0} {@code :250-260});
   * below it tag 6 stays unknown, as Conway's {@code TimelockRaw} has no such arm.
   */
  static NativeScript decodeChecked(CborReader r, int decoderVersion) {
    return decode(r, true, decoderVersion >= DIJKSTRA_DECODER_VERSION);
  }

  private static NativeScript decode(CborReader r, boolean checkKeyHashSize) {
    return decode(r, checkKeyHashSize, false);
  }

  private static NativeScript decode(
      CborReader r, boolean checkKeyHashSize, boolean requireGuardArm) {
    Deque<Frame> stack = new ArrayDeque<>();
    stack.push(new Frame(ROOT, 0, 1, false)); // the root frame captures exactly one script
    NativeScript justBuilt = null; // a completed sub-script awaiting attachment to its parent
    while (true) {
      Frame top = stack.peek();
      if (justBuilt != null) {
        top.children.add(justBuilt);
        justBuilt = null;
        if (top.remaining > 0) {
          top.remaining--; // a definite list consumed one element (indefinite stays at -1)
        }
      }
      // Is `top` finished? A definite list when its count reaches zero; an indefinite list when the
      // next token is the break marker (which tryReadBreak consumes). ROOT is always definite.
      boolean complete =
          top.remaining < 0 && top.kind != ROOT ? r.tryReadBreak() : top.remaining == 0;
      if (complete) {
        NativeScript node = build(top);
        if (top.headIndefinite) {
          requireBreak(r); // the script's own array: decodeRecordSum "TimelockRaw"'s break
        }
        stack.pop();
        if (stack.isEmpty()) {
          return node; // the root script is fully built
        }
        justBuilt = node; // hand the finished container up to its parent
        continue;
      }
      // `top` needs another sub-script: read one native_script head. A leaf is finished immediately
      // (becomes justBuilt); a container pushes a new frame whose children are read next.
      // Each script is a record-sum, either spelling at every decoder version: Summands
      // "TimelockRaw" (Allegra/Scripts.hs:235-245, a8202cd7f3), decodeRecordSum
      // "DijkstraNativeScriptRaw" (Dijkstra/Scripts.hs:292-315, d93c6546). An indefinite head is
      // closed by its break after the fields — right away for a leaf, after the sub-script list for
      // a container.
      long declared = r.readArrayHeader();
      boolean headIndef = declared < 0;
      // C-CRIT-01: reject only a tag that cannot be narrowed FAITHFULLY — a uint whose low 32 bits
      // would alias a valid tag (e.g. 0x1_0000_0004 -> 4). An alias-only guard (not readSmallTag,
      // which would over-reject a legit small out-of-range tag with the wrong exception): any value
      // that fits a non-negative int narrows exactly and reaches the switch unchanged, so a
      // Dijkstra
      // script_require_guard (tag 6) still hits the switch default -> IllegalStateException, the
      // form the Dijkstra witness-set path relies on to recognise/defer that novelty.
      long rawTag = r.readUInt();
      if (Long.compareUnsigned(rawTag, Integer.MAX_VALUE) > 0) {
        throw new CborException("native_script tag out of range: " + Long.toUnsignedString(rawTag));
      }
      int tag = (int) rawTag;
      // decodeRecordSum: a definite header must equal the record's size (matchSize,
      // Decoding/Decoder.hs:690-698 at a8202cd7f3): 3 for [3, n, scripts], else 2.
      boolean knownTag = tag <= 5 || (requireGuardArm && tag == 6);
      if (declared >= 0 && knownTag && declared != (tag == 3 ? 3 : 2)) {
        throw new CborException(
            "native_script tag " + tag + " has " + declared + " fields (record size mismatch)");
      }
      switch (tag) {
        case 0 -> {
          justBuilt =
              new NativeScript.Signature(
                  checkKeyHashSize
                      ? ConwayCbor.readHash(r, 28, "native script key hash")
                      : CborSegments.bytes(r.readByteString()));
          if (headIndef) {
            requireBreak(r);
          }
        }
        case 1 -> stack.push(new Frame(ALL, 0, listHeader(r), headIndef));
        case 2 -> stack.push(new Frame(ANY, 0, listHeader(r), headIndef));
        case 3 -> {
          // script_n_of_k threshold `n` is a signed int64 (conway.cddl `n : int64`; cardano-ledger
          // RequireMOf !Int decoded via decodeInt). Read the FULL signed 64-bit value: the old
          // `(int) r.readUInt()` truncated a hostile threshold — e.g. 0x1_0000_0001 aliased down to
          // 1, and 0x8000_0000_0000_0000 down to 0 — into the satisfiable range (accept-invalid,
          // C-CRIT-01-adjacent). readInt matches decodeInt exactly: it accepts the whole
          // [-2^63, 2^63-1] range across CBOR major 0/1 and rejects a magnitude outside it (as
          // decodeInt overflows the Int). The value is carried verbatim — no range check against
          // the sub-script count — so a huge threshold is unsatisfiable and a negative one
          // trivially
          // satisfied at evaluation, exactly as evalTimelock (`m <= satisfiedCount`) computes.
          long required = r.readInt();
          stack.push(new Frame(MOF, required, listHeader(r), headIndef));
        }
        case 4 -> {
          justBuilt = new NativeScript.InvalidBefore(r.readUInt());
          if (headIndef) {
            requireBreak(r);
          }
        }
        case 5 -> {
          justBuilt = new NativeScript.InvalidHereafter(r.readUInt());
          if (headIndef) {
            requireBreak(r);
          }
        }
        case 6 -> {
          if (!requireGuardArm) {
            // Conway has no tag 6: the Dijkstra witness-set path relies on this exception to
            // recognise the novelty when it decodes at a Conway version.
            throw new IllegalStateException("unknown native_script tag " + tag);
          }
          justBuilt = new NativeScript.RequireGuard(readGuardCredential(r));
          if (headIndef) {
            requireBreak(r);
          }
        }
        default -> throw new IllegalStateException("unknown native_script tag " + tag);
      }
    }
  }

  /**
   * A {@code credential = [0, addr_keyhash] / [1, script_hash]}: {@code decodeRecordSum
   * "Credential"} (cardano-ledger {@code d93c6546}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:327-343}) — a definite header of 2,
   * or an indefinite one closed right after its two fields — over a 28-byte hash.
   */
  private static Credential readGuardCredential(CborReader r) {
    long arity = r.readArrayHeader();
    if (arity >= 0 && arity != 2) {
      throw new CborException("credential must be a 2-element [type, hash], got " + arity);
    }
    long type = r.readUInt();
    if (type != 0 && type != 1) {
      throw new CborException("credential type must be 0 or 1, was " + Long.toUnsignedString(type));
    }
    byte[] hash = ConwayCbor.readHash(r, 28, "guard credential hash");
    if (arity < 0) {
      requireBreak(r);
    }
    return new Credential(type == 1, hash);
  }

  /** The break that closes an indefinite script head; anything else is "Excess terms in array". */
  private static void requireBreak(CborReader r) {
    if (!r.tryReadBreak()) {
      throw new CborException("excess terms in an indefinite-length native_script");
    }
  }

  /**
   * Read a sub-script list header; -1 if indefinite. The list is a {@code StrictSeq}, read by
   * {@code decodeStrictSeq} = {@code decodeCollection decodeListLenOrIndef} ({@code
   * Allegra/Scripts.hs:240-242}, {@code DecCBOR.hs:461-462}, {@code Decoding/Decoder.hs:1146-1147}
   * at {@code a8202cd7f3}; {@code Dijkstra/Scripts.hs:296-305} at {@code d93c6546}). That decoder
   * never calls {@code allowTag}, so a CBOR tag before the list, the set tag 258 included, is
   * refused here as any other token that is not a list head is.
   */
  private static long listHeader(CborReader r) {
    return r.readArrayHeader();
  }

  /** Finalize a frame into its {@link NativeScript} node. */
  private static NativeScript build(Frame f) {
    return switch (f.kind) {
      case ROOT -> f.children.get(0);
      case ALL -> new NativeScript.All(List.copyOf(f.children));
      case ANY -> new NativeScript.Any(List.copyOf(f.children));
      // No range check on the threshold: cardano-ledger accepts any int64 `n` at decode and lets
      // evalTimelock decide. Rejecting `n > #scripts` here would be reject-valid — a nested outer
      // M-of-N can still be satisfied by a sibling even when this sub-script is unsatisfiable.
      case MOF -> new NativeScript.MOf(f.required, List.copyOf(f.children));
      default -> throw new IllegalStateException("unknown native_script frame kind " + f.kind);
    };
  }
}
