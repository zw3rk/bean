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
package com.zw3rk.bean.plutus.uplc;

import java.util.Arrays;

/**
 * Validates that a byte sequence is a well-formed Plutus {@code Data} CBOR encoding — bean's
 * transliteration of upstream {@code PlutusCore.Data.decodeData}.
 *
 * <p><b>Why this exists (AR2-25).</b> bean stores {@code Data} as <em>raw CBOR bytes</em> ({@link
 * UplcAst.Const.DataValue}) and only inspects them when a {@code un*Data} / {@code chooseData}
 * builtin looks. Upstream does the opposite: {@code Data} is a validated ADT and its {@code Flat}
 * instance is derived {@code via FlatViaSerialise} ({@code
 * IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4}, {@code
 * plutus-core/plutus-core/src/PlutusCore/FlatInstances.hs:126}), whose decoder is
 *
 * <pre>
 *   decode = do
 *     errOrX &lt;- deserialiseOrFail &lt;$&gt; decode
 *     case errOrX of
 *       Left err -&gt; fail $ show err -- Here we embed a 'Serialise' error into a 'Flat' one.
 *       Right x -&gt; pure $ FlatViaSerialise x
 * </pre>
 *
 * ({@code Codec/Extras/FlatViaSerialise.hs:35-39}). So the moment a {@code con data} constant is
 * flat-decoded, upstream runs the full validating {@code decodeData} over its bytes and rejects the
 * whole script if the value prefix is off. Trailing bytes after the value are tolerated — {@code
 * deserialiseOrFail} discards the undecoded remainder, so they never fail the script (see {@link
 * #validateFlatConstant} for the prefix contract versus the stricter full-input {@link #validate}).
 * Without this pass a crafted {@code con data} constant carrying a &gt;64-byte definite bytestring,
 * an oversized bignum limb, a tag-102 index beyond {@code Word64}, a text string, or a float
 * decoded and evaluated in bean while the network rejected the script.
 *
 * <p><b>The rule set, verbatim</b> — {@code
 * plutus-core/plutus-core/src/PlutusCore/Data.hs:208-307}:
 *
 * <pre>
 *   decodeData :: Decoder s Data
 *   decodeData =
 *     CBOR.peekTokenType &gt;&gt;= \case
 *       CBOR.TypeUInt -&gt; I &lt;$&gt; CBOR.decodeInteger
 *       CBOR.TypeUInt64 -&gt; I &lt;$&gt; CBOR.decodeInteger
 *       CBOR.TypeNInt -&gt; I &lt;$&gt; CBOR.decodeInteger
 *       CBOR.TypeNInt64 -&gt; I &lt;$&gt; CBOR.decodeInteger
 *       CBOR.TypeInteger -&gt; I &lt;$&gt; decodeBoundedBigInteger
 *       CBOR.TypeBytes -&gt; B &lt;$&gt; decodeBoundedBytes
 *       CBOR.TypeBytesIndef -&gt; B . BSL.toStrict &lt;$&gt; decodeBoundedBytesIndef
 *       CBOR.TypeListLen -&gt; decodeList
 *       CBOR.TypeListLen64 -&gt; decodeList
 *       CBOR.TypeListLenIndef -&gt; decodeList
 *       CBOR.TypeMapLen -&gt; decodeMap
 *       CBOR.TypeMapLen64 -&gt; decodeMap
 *       CBOR.TypeMapLenIndef -&gt; decodeMap
 *       CBOR.TypeTag -&gt; decodeConstr
 *       CBOR.TypeTag64 -&gt; decodeConstr
 *       t -&gt; fail ("Unrecognized value of type " ++ show t)
 *
 *   decodeBoundedBytes = do
 *     b &lt;- CBOR.decodeBytes
 *     unless (BS.length b &lt;= 64) $ fail "ByteString exceeds 64 bytes"
 *     pure b
 *
 *   decodeBoundedBigInteger = do
 *     tag &lt;- CBOR.decodeTag
 *     bs &lt;- CBOR.peekTokenType &gt;&gt;= \case
 *             CBOR.TypeBytes -&gt; decodeBoundedBytes
 *             CBOR.TypeBytesIndef -&gt; BSL.toStrict &lt;$&gt; decodeBoundedBytesIndef
 *             t -&gt; fail ("Bignum must contain a byte string, got: " ++ show t)
 *     case tag of
 *       2 -&gt; pure $ CBOR.uintegerFromBytes bs
 *       3 -&gt; pure $ CBOR.nintegerFromBytes bs
 *       t -&gt; fail ("Bignum tag must be one of 2 or 3, got: " ++ show t)
 *
 *   decodeConstr =
 *     CBOR.decodeTag64 &gt;&gt;= \case
 *       102 -&gt; decodeConstrExtended
 *       t | 121 &lt;= t &amp;&amp; t &lt; 128 -&gt; Constr (fromIntegral t - 121) &lt;$&gt; decodeListOf decodeData
 *       t | 1280 &lt;= t &amp;&amp; t &lt; 1401 -&gt; Constr ((fromIntegral t - 1280) + 7) &lt;$&gt; decodeListOf decodeData
 *       t -&gt; fail ("Unrecognized tag " ++ show t)
 *     where
 *       decodeConstrExtended = do
 *         len &lt;- CBOR.decodeListLenOrIndef
 *         i &lt;- CBOR.decodeWord64
 *         args &lt;- decodeListOf decodeData
 *         case len of
 *           Nothing -&gt; do
 *             done &lt;- CBOR.decodeBreakOr
 *             unless done $ fail "Expected exactly two elements"
 *           Just n -&gt; unless (n == 2) $ fail "Expected exactly two elements"
 *         pure $ Constr (fromIntegral i) args
 * </pre>
 *
 * <p><b>Deliberately not canonicity-checking.</b> Upstream reads every header with cborg's plain
 * {@code decodeListLenOrIndef}/{@code decodeMapLenOrIndef}/{@code decodeInteger} — there is no
 * {@code decodeCanonical*} anywhere in {@code PlutusCore.Data} — so a non-minimal length header
 * (e.g. the 8-byte form for a count of 3) is <em>accepted</em>, exactly as the -42 remediation
 * established for the array path. Rejecting those would be a false-reject.
 *
 * <p><b>Failure class.</b> Raising from the flat decoder makes an invalid {@code Data} constant
 * fail the script's decode, which {@code Phase2Validator} turns into a failed redeemer — the same
 * shape upstream produces, where the flat decode failure fails the whole script deserialisation.
 *
 * <p><b>Where this is enforced.</b> {@code UplcFlatDecoder.decodeConstValue}'s {@code DATA} case
 * calls {@link #validateFlatConstant} — one call, on every {@code con data} constant, before the
 * bytes become a {@code DataValue}. That moves the C1/DOS-01 adversarial vector's failure from
 * evaluation (the {@code BuiltinCbor.decodeCborByteString} length guard) to decode; the
 * ledger-conway regression {@code Regression_C1_phase2_fail_closed_on_adversarial_cbor} still pins
 * it end-to-end at the {@code Phase2Validator} surface, now against the decode-time message, and
 * the length guard itself is pinned directly by {@code
 * Regression_ar2_25_con_data_constant_validation}. Everything below is exercised there too.
 *
 * <p><b>What is deliberately NOT enforced.</b> Trailing bytes after the Data value — see {@link
 * #validateFlatConstant}; upstream's {@code deserialiseOrFail} discards them, so refusing them
 * would be a false-reject. A bignum is only the exact header bytes {@code 0xC2}/{@code 0xC3}
 * (cborg's {@code TypeInteger}); a wide-form tag 2/3 ({@code 0xD8 0x02}) reaches {@code
 * decodeConstr} and fails "Unrecognized tag" upstream, and is refused here and in {@code
 * BuiltinCbor.classifyData}.
 */
final class PlutusDataValidator {

  private PlutusDataValidator() {}

  /** Upstream's {@code decodeBoundedBytes} limit: {@code unless (BS.length b <= 64)}. */
  private static final int MAX_LEAF_BYTES = 64;

  /**
   * Validate a flat {@code con data} constant's payload — <b>the production entry point</b>, and an
   * exact match for what {@code FlatViaSerialise.decode} does to it.
   *
   * <p>It validates the Data value at the start of {@code cbor} and stops there: bytes after it are
   * <em>tolerated</em>, because upstream tolerates them. {@code FlatViaSerialise.decode} runs
   * {@code Codec.Serialise.deserialiseOrFail} over the flat bytestring payload, and that function
   * discards the undecoded remainder (serialise-0.2.6.1, {@code Codec/Serialise.hs}):
   *
   * <pre>
   *   supplyAllInput _bs (CBOR.Read.Done _ _ x) = return (Right x)
   * </pre>
   *
   * <p>There is no leftover check anywhere on that path, so a payload carrying trailing bytes
   * decodes to a perfectly good {@code Data} upstream and the script runs. Rejecting it here would
   * be a false-reject — bean refusing a transaction the network accepts, which is the chain-split
   * direction and strictly worse than the over-accept this class closes.
   *
   * @throws IllegalArgumentException if the bytes do not start with a well-formed {@code Data}
   *     encoding
   */
  static void validateFlatConstant(byte[] cbor) {
    validatePrefix(cbor);
  }

  /**
   * Validate {@code cbor} as one complete Plutus {@code Data} value with nothing after it.
   *
   * <p>This is the stricter, self-delimiting contract — <em>not</em> the flat-constant contract;
   * see {@link #validateFlatConstant} for why upstream's flat decoder does not require it. Kept for
   * callers that own the whole buffer.
   *
   * @throws IllegalArgumentException if the bytes are not a well-formed {@code Data} encoding
   */
  static void validate(byte[] cbor) {
    int end = validatePrefix(cbor);
    if (end != cbor.length) {
      throw new IllegalArgumentException(
          "data: " + (cbor.length - end) + " trailing byte(s) after the Data value");
    }
  }

  /**
   * The iterative walk's stack as parallel primitive arrays grown by doubling (initial capacity
   * 32): exactly the fields the old per-node {@code Step} objects carried, with zero allocations
   * per node — one {@code WalkStack} per validation.
   *
   * <p>{@code VALUE} is a single {@code Data} node (carries {@code depth}). {@code SEQ} is a list
   * or map still owing {@code remaining} entries (indefinite sequences set {@code indefinite}
   * instead). A break is legal only on an entry boundary ({@code slot == 0}), matching {@code
   * decodeSequenceLenIndef}, which checks the break before each entry rather than between a map key
   * and its value. {@code BREAK} is the tag-102 indefinite-array terminator, checked after the two
   * elements.
   */
  private static final class WalkStack {
    static final int VALUE = 0;
    static final int SEQ = 1;
    static final int BREAK = 2;

    private int[] kind = new int[32];
    private int[] depth = new int[32]; // VALUE depth; SEQ child depth
    private int[] itemsPerEntry = new int[32];
    private boolean[] indefinite = new boolean[32];
    private long[] remaining = new long[32];
    private int[] slot = new int[32];
    private int size;

    boolean isEmpty() {
      return size == 0;
    }

    int peekKind() {
      return kind[size - 1];
    }

    int valueDepth() {
      return depth[size - 1];
    }

    int seqChildDepth() {
      return depth[size - 1];
    }

    int seqSlot() {
      return slot[size - 1];
    }

    boolean seqIndefinite() {
      return indefinite[size - 1];
    }

    long seqRemaining() {
      return remaining[size - 1];
    }

    void seqDecrementRemaining() {
      remaining[size - 1]--;
    }

    void seqAdvanceSlot() {
      int next = slot[size - 1] + 1;
      slot[size - 1] = next == itemsPerEntry[size - 1] ? 0 : next;
    }

    void pop() {
      size--;
    }

    void pushValue(int valueDepth) {
      push(VALUE, valueDepth, 0, false, 0);
    }

    void pushSequence(int childDepth, int entriesPerItem, boolean isIndefinite, long count) {
      push(SEQ, childDepth, entriesPerItem, isIndefinite, count);
    }

    void pushBreak() {
      push(BREAK, 0, 0, false, 0);
    }

    private void push(int k, int d, int entries, boolean indef, long count) {
      if (size == kind.length) {
        int next = kind.length * 2;
        kind = Arrays.copyOf(kind, next);
        depth = Arrays.copyOf(depth, next);
        itemsPerEntry = Arrays.copyOf(itemsPerEntry, next);
        indefinite = Arrays.copyOf(indefinite, next);
        remaining = Arrays.copyOf(remaining, next);
        slot = Arrays.copyOf(slot, next);
      }
      kind[size] = k;
      depth[size] = d;
      itemsPerEntry[size] = entries;
      indefinite[size] = indef;
      remaining[size] = count;
      slot[size] = 0;
      size++;
    }
  }

  private static final int RECURSION_LIMIT = 512;

  /** Validate the Data value at offset 0 and return the offset just past it. */
  private static int validatePrefix(byte[] cbor) {
    int[] pos = {0};
    validateValueRec(cbor, pos, 0);
    return pos[0];
  }

  private static void validateValueRec(byte[] b, int[] pos, int depth) {
    if (depth >= RECURSION_LIMIT) {
      validateSubtreeDeep(b, pos, depth);
      return;
    }
    int initial = readByte(b, pos, "value");
    int major = initial >> 5;
    int additional = initial & 0x1F;
    switch (major) {
      case 0, 1 -> skipDefiniteHeaderValue(b, pos, additional);
      case 2 -> validateBoundedBytes(b, pos, additional);
      case 4 -> validateSequenceRec(b, pos, additional, depth, 1);
      case 5 -> validateSequenceRec(b, pos, additional, depth, 2);
      case 6 -> validateTagRec(b, pos, additional, depth);
      default ->
          throw new IllegalArgumentException(
              "data: CBOR major type " + major + " is not a Plutus Data value");
    }
  }

  private static void validateSequenceRec(
      byte[] b, int[] pos, int additional, int depth, int itemsPerEntry) {
    int childDepth = depth + 1;
    if (additional == 31) {
      while (true) {
        if (pos[0] >= b.length) {
          throw new IllegalArgumentException(
              "data: indefinite-length sequence is not terminated by a break");
        }
        if ((b[pos[0]] & 0xFF) == 0xFF) {
          pos[0]++;
          return;
        }
        validateValueRec(b, pos, childDepth);
        if (itemsPerEntry == 2) {
          validateValueRec(b, pos, childDepth);
        }
      }
    }
    long n = definiteLength(b, pos, additional);
    if (n < 0) {
      throw new IllegalArgumentException("data: sequence length exceeds the signed 64-bit bound");
    }
    for (long i = 0; i < n; i++) {
      validateValueRec(b, pos, childDepth);
      if (itemsPerEntry == 2) {
        validateValueRec(b, pos, childDepth);
      }
    }
  }

  private static void validateTagRec(byte[] b, int[] pos, int additional, int depth) {
    if (additional == 31) {
      throw new IllegalArgumentException("data: indefinite-length CBOR tag");
    }
    long tag = definiteLength(b, pos, additional);
    if (additional < 24 && (tag == 2 || tag == 3)) {
      int inner = readByte(b, pos, "bignum payload");
      if ((inner >> 5) != 2) {
        throw new IllegalArgumentException("data: Bignum must contain a byte string");
      }
      validateBoundedBytes(b, pos, inner & 0x1F);
      return;
    }
    if ((tag >= 121 && tag < 128) || (tag >= 1280 && tag < 1401)) {
      int header = readByte(b, pos, "Constr fields");
      if ((header >> 5) != 4) {
        throw new IllegalArgumentException("data: Constr fields must be a CBOR array");
      }
      validateSequenceRec(b, pos, header & 0x1F, depth, 1);
      return;
    }
    if (tag == 102) {
      int header = readByte(b, pos, "general Constr");
      if ((header >> 5) != 4) {
        throw new IllegalArgumentException("data: general Constr must be a CBOR array");
      }
      int arrAdditional = header & 0x1F;
      boolean indefinite = arrAdditional == 31;
      if (!indefinite) {
        long n = definiteLength(b, pos, arrAdditional);
        if (n != 2) {
          throw new IllegalArgumentException("data: Expected exactly two elements, got " + n);
        }
      }
      int idxInitial = readByte(b, pos, "general Constr index");
      if ((idxInitial >> 5) != 0) {
        throw new IllegalArgumentException(
            "data: general Constr index must be an unsigned 64-bit integer");
      }
      skipDefiniteHeaderValue(b, pos, idxInitial & 0x1F);
      int argsHeader = readByte(b, pos, "general Constr fields");
      if ((argsHeader >> 5) != 4) {
        throw new IllegalArgumentException("data: general Constr fields must be a CBOR array");
      }
      validateSequenceRec(b, pos, argsHeader & 0x1F, depth, 1);
      if (indefinite) {
        int brk = readByte(b, pos, "general Constr break");
        if (brk != 0xFF) {
          throw new IllegalArgumentException("data: Expected exactly two elements");
        }
      }
      return;
    }
    throw new IllegalArgumentException("data: Unrecognized tag " + tag);
  }

  private static void validateSubtreeDeep(byte[] cbor, int[] pos, int startDepth) {
    WalkStack stack = new WalkStack();
    stack.pushValue(startDepth);
    while (!stack.isEmpty()) {
      int kind = stack.peekKind();
      if (kind == WalkStack.BREAK) {
        stack.pop();
        int brk = readByte(cbor, pos, "general Constr break");
        if (brk != 0xFF) {
          throw new IllegalArgumentException("data: Expected exactly two elements");
        }
        continue;
      }
      if (kind == WalkStack.SEQ) {
        if (stack.seqIndefinite()) {
          if (pos[0] >= cbor.length) {
            throw new IllegalArgumentException(
                "data: indefinite-length sequence is not terminated by a break");
          }
          if (stack.seqSlot() == 0 && (cbor[pos[0]] & 0xFF) == 0xFF) {
            pos[0]++;
            stack.pop();
            continue;
          }
        } else if (stack.seqSlot() == 0) {
          if (stack.seqRemaining() == 0) {
            stack.pop();
            continue;
          }
          stack.seqDecrementRemaining();
        }
        stack.seqAdvanceSlot();
        stack.pushValue(stack.seqChildDepth());
        continue;
      }
      int depth = stack.valueDepth();
      stack.pop();
      dispatchValue(cbor, pos, depth, stack);
    }
  }

  private static void dispatchValue(byte[] b, int[] pos, int depth, WalkStack stack) {
    if (depth > BuiltinCbor.MAX_DATA_DEPTH) {
      throw new IllegalArgumentException(
          "data: CBOR nesting exceeds " + BuiltinCbor.MAX_DATA_DEPTH);
    }
    int initial = readByte(b, pos, "value");
    int major = initial >> 5;
    int additional = initial & 0x1F;
    switch (major) {
      case 0, 1 -> skipDefiniteHeaderValue(b, pos, additional); // TypeUInt/TypeNInt (+64 forms)
      case 2 -> validateBoundedBytes(b, pos, additional);
      case 4 -> pushSequence(b, pos, additional, depth, 1, stack); // list
      case 5 -> pushSequence(b, pos, additional, depth, 2, stack); // map
      case 6 -> dispatchTag(b, pos, additional, depth, stack);
      default ->
          // major 3 = text string, major 7 = simple/float/bool/null: upstream's peekTokenType
          // catch-all `fail ("Unrecognized value of type " ++ show t)`.
          throw new IllegalArgumentException(
              "data: CBOR major type " + major + " is not a Plutus Data value");
    }
  }

  /** A list ({@code itemsPerEntry == 1}) or map ({@code itemsPerEntry == 2}) of {@code Data}. */
  private static void pushSequence(
      byte[] b, int[] pos, int additional, int depth, int itemsPerEntry, WalkStack stack) {
    if (additional == 31) {
      stack.pushSequence(depth + 1, itemsPerEntry, true, 0);
      return;
    }
    long n = definiteLength(b, pos, additional);
    if (n < 0) {
      throw new IllegalArgumentException("data: sequence length exceeds the signed 64-bit bound");
    }
    stack.pushSequence(depth + 1, itemsPerEntry, false, n);
  }

  /** A definite-length bytestring (≤64 bytes) or an indefinite one whose chunks are each ≤64. */
  private static void validateBoundedBytes(byte[] b, int[] pos, int additional) {
    if (additional == 31) {
      // decodeBoundedBytesIndef: a sequence of definite chunks, each itself size-checked.
      while (true) {
        int next = readByte(b, pos, "bytestring chunk");
        if (next == 0xFF) {
          return;
        }
        if ((next >> 5) != 2) {
          throw new IllegalArgumentException(
              "data: indefinite-length bytestring chunk is not a bytestring");
        }
        int chunkAdditional = next & 0x1F;
        if (chunkAdditional == 31) {
          throw new IllegalArgumentException("data: nested indefinite-length bytestring chunk");
        }
        requireBoundedChunk(b, pos, chunkAdditional);
      }
    }
    requireBoundedChunk(b, pos, additional);
  }

  private static void requireBoundedChunk(byte[] b, int[] pos, int additional) {
    long len = definiteLength(b, pos, additional);
    if (len > MAX_LEAF_BYTES) {
      throw new IllegalArgumentException("data: ByteString exceeds 64 bytes (" + len + ")");
    }
    advance(b, pos, len, "bytestring payload");
  }

  /** A CBOR tag: bignum (2/3) or a Constr tag (121-127, 1280-1400, 102). */
  private static void dispatchTag(byte[] b, int[] pos, int additional, int depth, WalkStack stack) {
    if (additional == 31) {
      throw new IllegalArgumentException("data: indefinite-length CBOR tag");
    }
    long tag = definiteLength(b, pos, additional);
    // Only the exact one-byte header 0xC2/0xC3 is a bignum (cborg's TypeInteger); a wide tag header
    // (additional >= 24) is TypeTag and fails "Unrecognized tag" below.
    if (additional < 24 && (tag == 2 || tag == 3)) {
      int inner = readByte(b, pos, "bignum payload");
      if ((inner >> 5) != 2) {
        throw new IllegalArgumentException("data: Bignum must contain a byte string");
      }
      validateBoundedBytes(b, pos, inner & 0x1F);
      return;
    }
    if ((tag >= 121 && tag < 128) || (tag >= 1280 && tag < 1401)) {
      int header = readByte(b, pos, "Constr fields");
      if ((header >> 5) != 4) {
        throw new IllegalArgumentException("data: Constr fields must be a CBOR array");
      }
      pushSequence(b, pos, header & 0x1F, depth, 1, stack);
      return;
    }
    if (tag == 102) {
      // decodeConstrExtended: [ i, args ] — exactly two elements, i a Word64.
      int header = readByte(b, pos, "general Constr");
      if ((header >> 5) != 4) {
        throw new IllegalArgumentException("data: general Constr must be a CBOR array");
      }
      int arrAdditional = header & 0x1F;
      boolean indefinite = arrAdditional == 31;
      if (!indefinite) {
        long n = definiteLength(b, pos, arrAdditional);
        if (n != 2) {
          throw new IllegalArgumentException("data: Expected exactly two elements, got " + n);
        }
      }
      // `CBOR.decodeWord64`: an unsigned integer in [0, 2^64). A negative integer, a bignum or any
      // other token fails — so a tag-102 index beyond Word64 is a decode error, not a big Constr
      // tag.
      int idxInitial = readByte(b, pos, "general Constr index");
      if ((idxInitial >> 5) != 0) {
        throw new IllegalArgumentException(
            "data: general Constr index must be an unsigned 64-bit integer");
      }
      skipDefiniteHeaderValue(b, pos, idxInitial & 0x1F);
      int argsHeader = readByte(b, pos, "general Constr fields");
      if ((argsHeader >> 5) != 4) {
        throw new IllegalArgumentException("data: general Constr fields must be a CBOR array");
      }
      // The break is checked after the argument list, so it is pushed first.
      if (indefinite) {
        stack.pushBreak();
      }
      pushSequence(b, pos, argsHeader & 0x1F, depth, 1, stack);
      return;
    }
    throw new IllegalArgumentException("data: Unrecognized tag " + tag);
  }

  /**
   * Consume the value that the {@code additional} bits of an already-read initial byte introduce,
   * for the header-only major types (unsigned/negative integer, tag). {@code additional} 28-30 is
   * not a valid CBOR encoding; 31 is indefinite and never valid here.
   */
  private static void skipDefiniteHeaderValue(byte[] b, int[] pos, int additional) {
    definiteLength(b, pos, additional);
  }

  /** Read a definite CBOR argument (the {@code additional} bits and any following length bytes). */
  private static long definiteLength(byte[] b, int[] pos, int additional) {
    if (additional < 24) {
      return additional;
    }
    int width =
        switch (additional) {
          case 24 -> 1;
          case 25 -> 2;
          case 26 -> 4;
          case 27 -> 8;
          default -> throw new IllegalArgumentException("data: invalid CBOR argument encoding");
        };
    long v = 0;
    for (int i = 0; i < width; i++) {
      v = (v << 8) | readByte(b, pos, "CBOR argument");
    }
    return v;
  }

  private static int readByte(byte[] b, int[] pos, String what) {
    if (pos[0] >= b.length) {
      throw new IllegalArgumentException("data: end of input reading " + what);
    }
    return b[pos[0]++] & 0xFF;
  }

  private static void advance(byte[] b, int[] pos, long n, String what) {
    if (n < 0 || pos[0] + n > b.length) {
      throw new IllegalArgumentException("data: end of input reading " + what);
    }
    pos[0] += (int) n;
  }
}
