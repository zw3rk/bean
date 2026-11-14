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

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Objects;

/**
 * Iterative {@code equals}, {@code hashCode} and {@code toString} for the composite {@link
 * NativeScript} records ({@link NativeScript.All}, {@link NativeScript.Any}, {@link
 * NativeScript.MOf}) (CBOR-DEPTH). The record defaults recurse through {@code List.hashCode} (and
 * {@code equals}, {@code toString}) into every sub-script, two JVM frames per level, and a native
 * script nests one level per 3 bytes with no limit upstream but {@code maxTxSize}. A script in an
 * output or a witness makes every record that holds it — {@code Transaction}, {@code
 * Transaction.Output}, {@code UtxoEntry}, {@code WitnessSet.NativeScriptWitness} — overflow the
 * stack when it is hashed (the replay's per-transaction collateral map), compared, or printed.
 *
 * <p>The verdicts are the record defaults': two trees are equal when they have the same shape, the
 * same {@code required} thresholds and equal leaves (each leaf by its own record {@code equals});
 * the strings are the record format. Only the hash values differ from the defaults, which the
 * {@link Object#hashCode} contract leaves free.
 */
final class NativeScriptTrees {

  private NativeScriptTrees() {}

  /**
   * The compact-constructor check of a composite: its list and every sub-script are non-null. The
   * decoder never builds either ({@code List.copyOf}); this keeps a hand-built tree to the shapes
   * the walks below are exact on (a null list would read as a leaf and re-enter {@code equals}).
   */
  static void requireChildren(List<NativeScript> scripts) {
    Objects.requireNonNull(scripts, "native script sub-script list");
    for (NativeScript script : scripts) {
      Objects.requireNonNull(script, "native script sub-script");
    }
  }

  /** The sub-scripts of a composite, or {@code null} for a leaf. */
  private static List<NativeScript> children(NativeScript script) {
    return switch (script) {
      case NativeScript.All a -> a.scripts();
      case NativeScript.Any a -> a.scripts();
      case NativeScript.MOf m -> m.scripts();
      default -> null;
    };
  }

  /** A composite's own contribution to its hash, before its children: kind, and threshold. */
  private static int seed(NativeScript composite) {
    return switch (composite) {
      case NativeScript.All a -> 1;
      case NativeScript.Any a -> 2;
      case NativeScript.MOf m -> 31 * 3 + Long.hashCode(m.required());
      default -> throw new IllegalArgumentException("not a composite: " + composite.getClass());
    };
  }

  /** A composite whose children are being hashed; {@code next} is the next child's index. */
  private static final class HashFrame {
    final List<NativeScript> children;
    int next;
    int hash;

    HashFrame(NativeScript composite) {
      this.children = children(composite);
      this.hash = seed(composite);
    }
  }

  /** {@code script.hashCode()}, post-order over an explicit stack. */
  static int hash(NativeScript script) {
    if (children(script) == null) {
      return script.hashCode(); // a leaf: its record hash, which reads no sub-script
    }
    Deque<HashFrame> stack = new ArrayDeque<>();
    stack.push(new HashFrame(script));
    while (true) {
      HashFrame top = stack.peek();
      if (top.next < top.children.size()) {
        NativeScript child = top.children.get(top.next++);
        if (children(child) == null) {
          top.hash = 31 * top.hash + child.hashCode();
        } else {
          stack.push(new HashFrame(child));
        }
        continue;
      }
      stack.pop();
      if (stack.isEmpty()) {
        return top.hash;
      }
      HashFrame parent = stack.peek();
      parent.hash = 31 * parent.hash + top.hash;
    }
  }

  /** The record {@code equals} of two trees, pair by pair over an explicit stack. */
  static boolean equal(NativeScript a, Object other) {
    if (!(other instanceof NativeScript b)) {
      return false;
    }
    Deque<NativeScript> left = new ArrayDeque<>();
    Deque<NativeScript> right = new ArrayDeque<>();
    left.push(a);
    right.push(b);
    while (!left.isEmpty()) {
      NativeScript x = left.pop();
      NativeScript y = right.pop();
      if (x == y) {
        continue;
      }
      List<NativeScript> xs = children(x);
      if (xs == null) {
        if (!x.equals(y)) { // a leaf: its record equals, which reads no sub-script
          return false;
        }
        continue;
      }
      if (x.getClass() != y.getClass()) {
        return false;
      }
      if (x instanceof NativeScript.MOf mx && mx.required() != ((NativeScript.MOf) y).required()) {
        return false;
      }
      List<NativeScript> ys = children(y);
      if (xs.size() != ys.size()) {
        return false;
      }
      for (int i = 0; i < xs.size(); i++) {
        // List.equals treats a null element as equal only to null; the decoder builds none.
        NativeScript xi = xs.get(i);
        NativeScript yi = ys.get(i);
        if (xi == null || yi == null) {
          if (xi != yi) {
            return false;
          }
          continue;
        }
        left.push(xi);
        right.push(yi);
      }
    }
    return true;
  }

  /** The record {@code toString} ({@code All[scripts=[…]]}), written over an explicit stack. */
  static String render(NativeScript script) {
    StringBuilder out = new StringBuilder();
    Deque<Object> pending = new ArrayDeque<>(); // a String to append or a script to render
    pending.push(script);
    while (!pending.isEmpty()) {
      Object item = pending.pop();
      if (!(item instanceof NativeScript s) || children(s) == null) {
        out.append(item); // a literal, or a leaf's record toString (null renders as "null")
        continue;
      }
      List<NativeScript> kids = children(s);
      String head =
          switch (s) {
            case NativeScript.All a -> "All[scripts=[";
            case NativeScript.Any a -> "Any[scripts=[";
            case NativeScript.MOf m -> "MOf[required=" + m.required() + ", scripts=[";
            default -> throw new IllegalStateException("not a composite");
          };
      // Pushed in reverse: head, child 0, ", ", child 1, ..., "]]".
      pending.push("]]");
      for (int i = kids.size() - 1; i >= 0; i--) {
        pending.push(kids.get(i) == null ? "null" : kids.get(i));
        if (i > 0) {
          pending.push(", ");
        }
      }
      pending.push(head);
    }
    return out.toString();
  }
}
