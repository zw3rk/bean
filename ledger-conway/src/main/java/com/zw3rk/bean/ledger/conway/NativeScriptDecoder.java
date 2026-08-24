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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.StrictCborReader;
import java.lang.foreign.ValueLayout;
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
 * call stack. It mirrors the previous recursive decoder's semantics exactly — including the
 * optional {@code 258} set tag on a sub-script list and the {@code n_of_k} threshold range check.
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
    final int required; // n_of_k threshold (MOF only)
    long remaining; // sub-scripts still to read; -1 = indefinite (read until break)
    final List<NativeScript> children = new ArrayList<>();

    Frame(int kind, int required, long remaining) {
      this.kind = kind;
      this.required = required;
      this.remaining = remaining;
    }
  }

  /** Decode one native script from a reader positioned at its {@code [tag, ...]} array. */
  static NativeScript decode(CborReader r) {
    Deque<Frame> stack = new ArrayDeque<>();
    stack.push(new Frame(ROOT, 0, 1)); // the root frame captures exactly one script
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
        stack.pop();
        if (stack.isEmpty()) {
          return node; // the root script is fully built
        }
        justBuilt = node; // hand the finished container up to its parent
        continue;
      }
      // `top` needs another sub-script: read one native_script head. A leaf is finished immediately
      // (becomes justBuilt); a container pushes a new frame whose children are read next.
      r.readArrayHeader();
      // native_script tags are the closed set 0..5; the node's bounded-word decoder fails any
      // other value, so validate the full 64-bit argument before narrowing (C-CRIT-01) — the old
      // `(int)` cast let a uint ≥ 2^32 whose low 32 bits land in 0..5 alias a valid tag.
      int tag = new StrictCborReader(r).readSmallTag(5);
      switch (tag) {
        case 0 ->
            justBuilt =
                new NativeScript.Signature(r.readByteString().toArray(ValueLayout.JAVA_BYTE));
        case 1 -> stack.push(new Frame(ALL, 0, listHeader(r)));
        case 2 -> stack.push(new Frame(ANY, 0, listHeader(r)));
        case 3 -> {
          int required = (int) r.readUInt();
          stack.push(new Frame(MOF, required, listHeader(r)));
        }
        case 4 -> justBuilt = new NativeScript.InvalidBefore(r.readUInt());
        case 5 -> justBuilt = new NativeScript.InvalidHereafter(r.readUInt());
        default -> throw new IllegalStateException("unknown native_script tag " + tag);
      }
    }
  }

  /**
   * Read a sub-script list header, tolerating an optional {@code 258} set tag; -1 if indefinite.
   */
  private static long listHeader(CborReader r) {
    if (r.peekMajorType() == 6) {
      r.readTag(); // tolerate an optional set tag (258)
    }
    return r.readArrayHeader();
  }

  /** Finalize a frame into its {@link NativeScript} node. */
  private static NativeScript build(Frame f) {
    return switch (f.kind) {
      case ROOT -> f.children.get(0);
      case ALL -> new NativeScript.All(List.copyOf(f.children));
      case ANY -> new NativeScript.Any(List.copyOf(f.children));
      case MOF -> {
        // Reject a threshold outside [0, #scripts]: a negative n would be trivially satisfied
        // (count >= n always holds), an oversized n never (matches the recursive decoder).
        if (f.required < 0 || f.required > f.children.size()) {
          throw new IllegalStateException(
              "native_script n_of_k: required "
                  + f.required
                  + " out of [0, "
                  + f.children.size()
                  + "]");
        }
        yield new NativeScript.MOf(f.required, List.copyOf(f.children));
      }
      default -> throw new IllegalStateException("unknown native_script frame kind " + f.kind);
    };
  }
}
