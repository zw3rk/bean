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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * CBOR-DEPTH (review F7): the snapshot reader validates every UTxO inline datum and canonicalises
 * every native reference script, and both walks recursed with a cap of 512 levels. Upstream bounds
 * those items by the transaction that made them, not by depth, and a datum level is one byte, so
 * anyone could put a UTxO on chain that made bean refuse to import a snapshot holding it. The walks
 * are now iterative and uncapped.
 *
 * <p>(+) Below the old cap the new walks give the old ones' bytes and refusals (the recursive code
 * is kept here as the oracle) on random semantic CBOR and its mutations; (-) a UTxO whose inline
 * datum nests 300 000 levels, and one whose native reference script nests 100 000, decode on a 512
 * KiB stack with their bytes intact.
 */
final class Regression_deep_snapshot_datum_and_native_script {

  private static final HexFormat HEX = HexFormat.of();
  private static final String ENTERPRISE =
      "1d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf02";

  // ---- the recursive walks this replaced, verbatim but for names: the oracle -------------------

  private static final int OLD_MAX_DEPTH = 512;

  private static byte[] oldCanonical(byte[] source, String label) {
    try {
      MemorySegment segment = MemorySegment.ofArray(source);
      CborReader reader = new CborReader(segment);
      byte[] canonical = oldCanonical(reader, segment, 0);
      if (reader.hasRemaining()) {
        throw new LedgerSnapshotCodec.DecodeException(label + " has trailing bytes");
      }
      return canonical;
    } catch (LedgerSnapshotCodec.DecodeException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new LedgerSnapshotCodec.DecodeException(
          "malformed " + label + " CBOR: " + safeMessage(e), e);
    }
  }

  private static byte[] oldCanonical(CborReader reader, MemorySegment source, int depth) {
    if (depth > OLD_MAX_DEPTH) {
      throw new LedgerSnapshotCodec.DecodeException(
          "semantic CBOR nesting exceeds " + OLD_MAX_DEPTH);
    }
    int major = reader.peekMajorType();
    CborWriter writer = new CborWriter();
    return switch (major) {
      case 0, 1 -> writer.writeInteger(reader.readBigInteger()).toByteArray();
      case 2 -> writer.writeBytes(CborSegments.bytes(reader.readByteString())).toByteArray();
      case 3 ->
          throw new LedgerSnapshotCodec.DecodeException(
              "text strings are outside Plutus-data/native-script semantic CBOR");
      case 4 -> {
        long count = reader.readArrayHeader();
        List<byte[]> children = new ArrayList<>();
        if (count < 0) {
          while (!reader.tryReadBreak()) {
            children.add(oldCanonical(reader, source, depth + 1));
          }
        } else {
          for (long i = 0; i < count; i++) {
            children.add(oldCanonical(reader, source, depth + 1));
          }
        }
        writer.writeArrayHeader(children.size());
        children.forEach(writer::writeEncoded);
        yield writer.toByteArray();
      }
      case 5 -> {
        long count = reader.readMapHeader();
        List<byte[][]> entries = new ArrayList<>();
        if (count < 0) {
          while (!reader.tryReadBreak()) {
            entries.add(
                new byte[][] {
                  oldCanonical(reader, source, depth + 1), oldCanonical(reader, source, depth + 1)
                });
          }
        } else {
          for (long i = 0; i < count; i++) {
            entries.add(
                new byte[][] {
                  oldCanonical(reader, source, depth + 1), oldCanonical(reader, source, depth + 1)
                });
          }
        }
        writer.writeMapHeader(entries.size());
        entries.forEach(entry -> writer.writeEncoded(entry[0]).writeEncoded(entry[1]));
        yield writer.toByteArray();
      }
      case 6 -> {
        long tag = reader.readTag();
        if (tag == 2 || tag == 3) {
          byte[] magnitude = CborSegments.bytes(reader.readByteString());
          BigInteger unsigned = new BigInteger(1, magnitude);
          BigInteger value = tag == 2 ? unsigned : BigInteger.valueOf(-1).subtract(unsigned);
          yield writer.writeInteger(value).toByteArray();
        }
        byte[] child = oldCanonical(reader, source, depth + 1);
        yield writer.writeTag(tag).writeEncoded(child).toByteArray();
      }
      case 7 -> {
        int initial = source.get(ValueLayout.JAVA_BYTE, reader.position()) & 0xFF;
        if (initial == 0xF4 || initial == 0xF5) {
          yield writer.writeBool(reader.readBool()).toByteArray();
        }
        if (initial == 0xF6) {
          reader.readNull();
          yield writer.writeNull().toByteArray();
        }
        throw new LedgerSnapshotCodec.DecodeException(
            "unsupported semantic CBOR simple/float value 0x" + Integer.toHexString(initial));
      }
      default -> throw new LedgerSnapshotCodec.DecodeException("unknown CBOR major type " + major);
    };
  }

  private static String safeMessage(Throwable failure) {
    String message = failure.getMessage();
    return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
  }

  // ---- random semantic CBOR
  // ----------------------------------------------------------------------

  private static void item(Random rnd, CborWriter w, int depth) {
    int pick = depth >= 12 ? rnd.nextInt(4) : rnd.nextInt(11);
    switch (pick) {
      case 0 -> w.writeInteger(BigInteger.valueOf(rnd.nextLong()));
      case 1 -> w.writeInteger(new BigInteger(70 + rnd.nextInt(60), rnd).negate());
      case 2 -> {
        byte[] b = new byte[rnd.nextInt(40)];
        rnd.nextBytes(b);
        w.writeBytes(b);
      }
      case 3 -> w.writeNull();
      case 4, 5 -> { // definite or indefinite array
        int n = rnd.nextInt(5);
        boolean indefinite = pick == 5;
        if (indefinite) {
          w.writeEncoded(new byte[] {(byte) 0x9f});
        } else {
          w.writeArrayHeader(n);
        }
        for (int i = 0; i < n; i++) {
          item(rnd, w, depth + 1);
        }
        if (indefinite) {
          w.writeEncoded(new byte[] {(byte) 0xff});
        }
      }
      case 6, 7 -> { // definite or indefinite map, keys repeat sometimes
        int n = rnd.nextInt(4);
        boolean indefinite = pick == 7;
        if (indefinite) {
          w.writeEncoded(new byte[] {(byte) 0xbf});
        } else {
          w.writeMapHeader(n);
        }
        for (int i = 0; i < n; i++) {
          item(rnd, w, depth + 1);
          item(rnd, w, depth + 1);
        }
        if (indefinite) {
          w.writeEncoded(new byte[] {(byte) 0xff});
        }
      }
      case 8 -> { // a bignum tag, sometimes with an empty or leading-zero magnitude
        byte[] magnitude = new byte[rnd.nextInt(12)];
        rnd.nextBytes(magnitude);
        w.writeTag(2 + rnd.nextInt(2)).writeBytes(magnitude);
      }
      case 9 -> { // a constructor tag, or another tag
        long[] tags = {121, 122, 127, 1280, 102, 24, 30};
        w.writeTag(tags[rnd.nextInt(tags.length)]);
        item(rnd, w, depth + 1);
      }
      default -> w.writeBool(rnd.nextBoolean());
    }
  }

  private static byte[] randomItem(Random rnd) {
    CborWriter w = new CborWriter();
    item(rnd, w, 0);
    return w.toByteArray();
  }

  /** A refusal's class and message, or the canonical bytes, as one comparable string. */
  private static String outcome(java.util.function.Supplier<byte[]> run) {
    try {
      return "ok " + HEX.formatHex(run.get());
    } catch (RuntimeException e) {
      return e.getClass().getName() + ": " + e.getMessage();
    }
  }

  private static String validated(byte[] source) {
    return outcome(
        () -> {
          LedgerSnapshotCodec.validateSemanticItem(source, "probe");
          return new byte[0];
        });
  }

  /** (+) The iterative walks give the recursive walks' bytes and refusals below the old cap. */
  @Test
  void iterativeWalksAgreeWithTheRecursiveOracle() {
    Random rnd = new Random(0xF7F7);
    int refused = 0;
    int accepted = 0;
    for (int i = 0; i < 4_000; i++) {
      byte[] source = randomItem(rnd);
      List<byte[]> cases = new ArrayList<>();
      cases.add(source);
      // Mutations: one flipped byte, a truncation, a trailing byte, a text or float head inside.
      byte[] flipped = source.clone();
      flipped[rnd.nextInt(flipped.length)] ^= (byte) (1 << rnd.nextInt(8));
      cases.add(flipped);
      if (source.length > 1) {
        cases.add(Arrays.copyOf(source, rnd.nextInt(source.length)));
      }
      cases.add(Arrays.copyOf(source, source.length + 1));
      byte[] text = source.clone();
      text[rnd.nextInt(text.length)] = (byte) 0x61;
      cases.add(text);
      byte[] floating = source.clone();
      floating[rnd.nextInt(floating.length)] = (byte) 0xf9;
      cases.add(floating);
      for (byte[] c : cases) {
        String expected = outcome(() -> oldCanonical(c, "probe"));
        assertEquals(expected, outcome(() -> LedgerSnapshotCodec.canonicalItem(c, "probe")));
        // The validator refuses exactly what the canonicaliser refuses, with the same message.
        String valid = validated(c);
        if (expected.startsWith("ok ")) {
          assertEquals("ok ", valid, HEX.formatHex(c));
          accepted++;
        } else {
          assertEquals(expected, valid, HEX.formatHex(c));
          refused++;
        }
      }
    }
    assertTrue(
        accepted > 4_000 && refused > 4_000, accepted + " accepted, " + refused + " refused");
  }

  // ---- deep UTxO entries through the snapshot output decoder
  // -------------------------------------

  private static LedgerSnapshotReader.Limits roomy() {
    return new LedgerSnapshotReader.Limits(
        1L << 24, 1L << 24, 100, 1 << 22, 1 << 16, 100, 1 << 21, 1 << 21);
  }

  private static byte[] varLen(long value) {
    byte[] result = new byte[10];
    int position = result.length;
    result[--position] = (byte) (value & 0x7F);
    value >>>= 7;
    while (value != 0) {
      result[--position] = (byte) (0x80 | (value & 0x7F));
      value >>>= 7;
    }
    return Arrays.copyOfRange(result, position, result.length);
  }

  private static byte[] concat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.writeBytes(p);
    }
    return out.toByteArray();
  }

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
            "deep-snapshot-entry",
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

  /** (-) An inline datum of 300 000 levels decodes, verbatim, on a 512 KiB stack. */
  @Test
  void aDeepInlineDatumUtxoDecodes() throws Exception {
    // [_ [_ ... [_ 0] ...]] mixed with definite heads: 1-2 bytes a level.
    ByteArrayOutputStream d = new ByteArrayOutputStream();
    int levels = 300_000;
    for (int i = 0; i < levels; i++) {
      d.write(i % 2 == 0 ? 0x81 : 0x9f);
    }
    d.write(0x00);
    for (int i = levels - 1; i >= 0; i--) {
      if (i % 2 != 0) {
        d.write(0xff);
      }
    }
    byte[] datum = d.toByteArray();
    byte[] memPack = concat(HEX.parseHex("04" + ENTERPRISE + "0001"), varLen(datum.length), datum);
    AtomicReference<LedgerSnapshotReader.Output> out = new AtomicReference<>();
    onStack(512 * 1024, () -> out.set(LedgerSnapshotCodec.decodeOutput(memPack, 0, roomy())));
    LedgerSnapshotReader.InlineDatum read = (LedgerSnapshotReader.InlineDatum) out.get().datum();
    assertArrayEquals(datum, read.cbor(), "kept verbatim");
  }

  /** (-) A native reference script of 100 000 levels decodes, verbatim, on a 512 KiB stack. */
  @Test
  void aDeepNativeReferenceScriptUtxoDecodes() throws Exception {
    ByteArrayOutputStream s = new ByteArrayOutputStream();
    int levels = 100_000;
    for (int i = 0; i < levels; i++) {
      s.writeBytes(i % 2 == 0 ? HEX.parseHex("820181") : HEX.parseHex("82029f"));
    }
    s.writeBytes(HEX.parseHex("8200581c"));
    s.writeBytes(new byte[28]);
    for (int i = levels - 1; i >= 0; i--) {
      if (i % 2 != 0) {
        s.write(0xff);
      }
    }
    byte[] script = s.toByteArray();
    byte[] memPack =
        concat(
            HEX.parseHex("05" + ENTERPRISE + "0001" + "00" + "00"), varLen(script.length), script);
    AtomicReference<LedgerSnapshotReader.Output> out = new AtomicReference<>();
    onStack(512 * 1024, () -> out.set(LedgerSnapshotCodec.decodeOutput(memPack, 0, roomy())));
    LedgerSnapshotReader.NativeScript read =
        (LedgerSnapshotReader.NativeScript) out.get().referenceScript().orElseThrow();
    assertArrayEquals(script, read.cbor(), "kept verbatim");
    // Its canonical form is the all-definite re-framing, written linearly.
    byte[] canonical = LedgerSnapshotCodec.canonicalItem(script, "probe");
    ByteArrayOutputStream expected = new ByteArrayOutputStream();
    for (int i = 0; i < levels; i++) {
      expected.writeBytes(i % 2 == 0 ? HEX.parseHex("820181") : HEX.parseHex("820281"));
    }
    expected.writeBytes(HEX.parseHex("8200581c"));
    expected.writeBytes(new byte[28]);
    assertArrayEquals(expected.toByteArray(), canonical);
  }
}
