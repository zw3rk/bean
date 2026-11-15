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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * From PV 12 the witness-set decoder hashes each native script's canonical encoding to refuse a
 * duplicate (key 1, {@code Alonzo/TxWits.hs:700-715} at {@code 505fa722}). That canonical writer
 * recursed once per nesting level, so a peer transaction nesting a few thousand {@code script_all}
 * levels (3 bytes each; preprod slot 133883340 carries 5 383) overflowed a 1 MiB thread stack and
 * the {@link StackOverflowError} escaped the admission path. The writer is now iterative.
 *
 * <p>(+) the iterative writer is byte-identical to the recursive one (kept here as the oracle) on
 * random trees over every constructor; (-) a 300 000-level script decodes at PV 12 on a 512 KiB
 * stack, and its duplicate is still refused.
 */
final class Regression_deep_native_script_canonical_hash {

  private static final HexFormat HEX = HexFormat.of();

  /** The recursive writer this fix replaced, verbatim: the byte-identity oracle. */
  private static void oracle(CborWriter w, NativeScript script) {
    switch (script) {
      case NativeScript.Signature s -> w.writeArrayHeader(2).writeUInt(0).writeBytes(s.keyHash());
      case NativeScript.All a -> {
        w.writeArrayHeader(2).writeUInt(1);
        w.writeArrayHeader(a.scripts().size());
        for (NativeScript sub : a.scripts()) {
          oracle(w, sub);
        }
      }
      case NativeScript.Any a -> {
        w.writeArrayHeader(2).writeUInt(2);
        w.writeArrayHeader(a.scripts().size());
        for (NativeScript sub : a.scripts()) {
          oracle(w, sub);
        }
      }
      case NativeScript.MOf m -> {
        w.writeArrayHeader(3).writeUInt(3).writeInt(m.required());
        w.writeArrayHeader(m.scripts().size());
        for (NativeScript sub : m.scripts()) {
          oracle(w, sub);
        }
      }
      case NativeScript.InvalidBefore b -> w.writeArrayHeader(2).writeUInt(4).writeUInt(b.slot());
      case NativeScript.InvalidHereafter h ->
          w.writeArrayHeader(2).writeUInt(5).writeUInt(h.slot());
      case NativeScript.RequireGuard g -> {
        Credential c = g.credential();
        w.writeArrayHeader(2)
            .writeUInt(6)
            .writeArrayHeader(2)
            .writeUInt(c.isScript() ? 1 : 0)
            .writeBytes(c.hash());
      }
    }
  }

  private static byte[] oracleBytes(NativeScript script) {
    CborWriter w = new CborWriter();
    oracle(w, script);
    return w.toByteArray();
  }

  private static byte[] hash28(Random rnd) {
    byte[] h = new byte[28];
    rnd.nextBytes(h);
    return h;
  }

  /** A slot or threshold: small, at a CBOR head boundary, or anywhere in 64 bits (signed too). */
  private static long edgyLong(Random rnd) {
    long[] edges = {
      0,
      1,
      23,
      24,
      255,
      256,
      65_535,
      65_536,
      0xFFFF_FFFFL,
      0x1_0000_0000L,
      Long.MAX_VALUE,
      -1,
      Long.MIN_VALUE,
      -24,
      -25
    };
    return rnd.nextInt(3) == 0 ? edges[rnd.nextInt(edges.length)] : rnd.nextLong();
  }

  private static NativeScript leaf(Random rnd) {
    return switch (rnd.nextInt(5)) {
      case 0 -> new NativeScript.Signature(hash28(rnd));
      case 1 -> new NativeScript.InvalidBefore(edgyLong(rnd));
      case 2 -> new NativeScript.InvalidHereafter(edgyLong(rnd));
      case 3 -> new NativeScript.RequireGuard(Credential.keyHash(hash28(rnd)));
      default -> new NativeScript.RequireGuard(Credential.scriptHash(hash28(rnd)));
    };
  }

  /**
   * A random tree of at most {@code depth} levels. Fan-out is usually small, sometimes wide (past
   * the 23 / 255 element head boundaries), and wide only near the root so the tree stays small.
   */
  private static NativeScript tree(Random rnd, int depth, int level) {
    if (depth == 0 || rnd.nextInt(6) == 0) {
      return leaf(rnd);
    }
    int width;
    int roll = rnd.nextInt(20);
    if (roll == 0 && level < 2) {
      width = 256 + rnd.nextInt(50);
    } else if (roll < 3 && level < 4) {
      width = 20 + rnd.nextInt(10);
    } else {
      width = rnd.nextInt(4); // 0..3: empty lists too
    }
    List<NativeScript> children = new ArrayList<>(width);
    for (int i = 0; i < width; i++) {
      // At most one deep spine per node keeps a 50-level tree from growing exponentially.
      children.add(tree(rnd, i == 0 ? depth - 1 : Math.min(depth - 1, 2), level + 1));
    }
    return switch (rnd.nextInt(3)) {
      case 0 -> new NativeScript.All(List.copyOf(children));
      case 1 -> new NativeScript.Any(List.copyOf(children));
      default -> new NativeScript.MOf(edgyLong(rnd), List.copyOf(children));
    };
  }

  /** (+) The iterative writer writes the recursive writer's bytes on every tree, depth 0..50. */
  @Test
  void iterativeWriterIsByteIdenticalToTheRecursiveOracle() {
    Random rnd = new Random(0x5EED_DEE9L);
    int trees = 0;
    for (int depth = 0; depth <= 50; depth++) {
      for (int i = 0; i < 40; i++) {
        NativeScript script = tree(rnd, depth, 0);
        assertArrayEquals(
            oracleBytes(script),
            ConwayTx.canonicalNativeScript(script),
            "depth " + depth + " tree " + i);
        trees++;
      }
    }
    // Every constructor at the root alone, too.
    for (int i = 0; i < 200; i++) {
      NativeScript script = leaf(rnd);
      assertArrayEquals(oracleBytes(script), ConwayTx.canonicalNativeScript(script));
      trees++;
    }
    assertEquals(51 * 40 + 200, trees);
  }

  /**
   * (+) The canonical bytes of a decoded tree are its definite re-encoding, whatever the framing.
   */
  @Test
  void decodedTreeCanonicalisesToTheOracleAcrossFraming() {
    Random rnd = new Random(42);
    for (int i = 0; i < 300; i++) {
      NativeScript script = tree(rnd, 1 + rnd.nextInt(12), 0);
      byte[] definite = oracleBytes(script);
      NativeScript decoded = NativeScript.decodeChecked(definite, 12);
      assertArrayEquals(definite, ConwayTx.canonicalNativeScript(decoded), "tree " + i);
    }
  }

  /**
   * {@code script_all}/{@code script_any}/{@code n_of_k} levels around one signature, 3-4 B each.
   */
  private static byte[] deepScript(int levels, boolean indefiniteOuter) {
    CborWriter w = new CborWriter();
    byte[] out;
    w.writeArrayHeader(2).writeUInt(1).writeArrayHeader(1); // outermost: script_all
    for (int i = 1; i < levels; i++) {
      switch (i % 3) {
        case 0 -> w.writeArrayHeader(2).writeUInt(1).writeArrayHeader(1); // script_all
        case 1 -> w.writeArrayHeader(2).writeUInt(2).writeArrayHeader(1); // script_any
        default -> w.writeArrayHeader(3).writeUInt(3).writeUInt(1).writeArrayHeader(1); // 1 of 1
      }
    }
    w.writeArrayHeader(2).writeUInt(0).writeBytes(new byte[28]);
    out = w.toByteArray();
    if (indefiniteOuter) {
      // [1, [ ... ]] -> [_ 1, [ ... ] ]: the same script, an indefinite outermost head.
      byte[] framed = new byte[out.length + 1];
      framed[0] = (byte) 0x9f;
      System.arraycopy(out, 1, framed, 1, out.length - 1);
      framed[out.length] = (byte) 0xff;
      out = framed;
    }
    return out;
  }

  /** {@code {1: [scripts...]}}: a witness set holding only native scripts. */
  private static byte[] witnessSet(byte[]... scripts) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(1).writeArrayHeader(scripts.length);
    byte[] head = w.toByteArray();
    int len = head.length;
    for (byte[] s : scripts) {
      len += s.length;
    }
    byte[] out = new byte[len];
    System.arraycopy(head, 0, out, 0, head.length);
    int at = head.length;
    for (byte[] s : scripts) {
      System.arraycopy(s, 0, out, at, s.length);
      at += s.length;
    }
    return out;
  }

  /**
   * Run {@code body} on a fresh platform thread of {@code stackBytes}, rethrowing what it threw.
   */
  private static void onStack(long stackBytes, Runnable body) throws Exception {
    AtomicReference<Throwable> thrown = new AtomicReference<>();
    Thread t =
        new Thread(
            null,
            () -> {
              try {
                body.run();
              } catch (Throwable e) {
                thrown.set(e);
              }
            },
            "deep-native-script",
            stackBytes);
    t.start();
    t.join();
    if (thrown.get() instanceof Exception e) {
      throw e;
    }
    if (thrown.get() instanceof Error e) {
      throw e;
    }
  }

  /** (-) 300 000 levels (~1 MiB) decode at PV 12 on a 512 KiB stack. */
  @Test
  void threeHundredThousandLevelsDecodeAtPv12OnA512KiBStack() throws Exception {
    byte[] script = deepScript(300_000, false);
    assertTrue(script.length > 900_000, "near the 1 MiB admission ceiling: " + script.length);
    byte[] ws = witnessSet(script);
    AtomicReference<WitnessSet> decoded = new AtomicReference<>();
    onStack(512 * 1024, () -> decoded.set(ConwayTx.decodeWitnessSet(ws, 12)));
    assertEquals(1, decoded.get().nativeScripts().size());
    // The stored witness keeps the verbatim bytes and their hash.
    assertArrayEquals(script, decoded.get().nativeScripts().get(0).rawScript());
  }

  /** (-) A deep script held twice, framed two ways, is still one element at PV 12. */
  @Test
  void deepDuplicateAcrossFramingIsStillRefusedAtPv12() throws Exception {
    byte[] ws = witnessSet(deepScript(120_000, false), deepScript(120_000, true));
    AtomicReference<CborException> refused = new AtomicReference<>();
    onStack(
        512 * 1024,
        () -> {
          try {
            ConwayTx.decodeWitnessSet(ws, 12);
          } catch (CborException e) {
            refused.set(e);
          }
        });
    assertTrue(
        refused.get() != null && refused.get().getMessage().contains("duplicate native_script"),
        String.valueOf(refused.get()));
    // Below PV 12 the field enforces no uniqueness: both scripts are kept.
    AtomicReference<WitnessSet> kept = new AtomicReference<>();
    onStack(512 * 1024, () -> kept.set(ConwayTx.decodeWitnessSet(ws, 11)));
    assertEquals(2, kept.get().nativeScripts().size());
    assertEquals(
        HEX.formatHex(NativeScript.hashOf(deepScript(10, false))),
        HEX.formatHex(
            NativeScript.hashOf(
                ConwayTx.canonicalNativeScript(
                    NativeScript.decodeChecked(deepScript(10, true), 12)))),
        "two framings of one script share the canonical hash");
  }
}
