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
package com.zw3rk.bean.plutus.uplc.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatDecoder;
import java.math.BigInteger;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Regression: bean's flat decoder must decode the <b>real Plutus flat wire
 * format</b>, not a bean-internal scheme.
 *
 * <p>The decoder formerly read a constant's type as a single natural and its
 * byte strings as a single length-prefixed run. The real format encodes the type
 * as a list of 4-bit tags (a pre-order traversal with tag 7 = type application,
 * so {@code (list a)} = {@code [7,5,a]} and {@code (pair a b)} = {@code [7,7,6,a,b]})
 * and byte strings / data as byte-aligned chunked blocks. So bean could not
 * decode any real on-chain script (whose fully-applied form carries
 * {@code data}/list/pair constants — the ScriptContext).
 *
 * <p>These vectors are real-format flat bytes produced by the PluC reference
 * (independent of bean's own encoder, so they pin the wire format rather than a
 * round-trip). See lode/research/plutus/onchain-differential.md.
 */
class Regression_flat_real_wire_format {

    private static final HexFormat HEX = HexFormat.of();

    private static UplcAst.Const decodeConst(String flatHex) {
        UplcAst.Program p = UplcFlatDecoder.decode(HEX.parseHex(flatHex));
        assertEquals(new UplcAst.Version(1, 1, 0), p.version());
        return assertInstanceOf(UplcAst.Term.Constant.class, p.term()).value();
    }

    @Test
    void decodesRealFormatListInteger() {
        // (con (list integer) [7, 11, 13]) — type [apply, list, integer] + framed elements
        var c = assertInstanceOf(UplcAst.Const.ProtoList.class, decodeConst("0101004bd608745a3401"));
        assertEquals(3, c.elements().size());
        assertEquals(BigInteger.valueOf(7), ((UplcAst.Const.IntegerValue) c.elements().get(0)).value());
        assertEquals(BigInteger.valueOf(11), ((UplcAst.Const.IntegerValue) c.elements().get(1)).value());
        assertEquals(BigInteger.valueOf(13), ((UplcAst.Const.IntegerValue) c.elements().get(2)).value());
    }

    @Test
    void decodesRealFormatByteStringChunked() {
        // (con bytestring #cafebabedeadbeef) — byte-aligned chunked blocks
        var c = assertInstanceOf(UplcAst.Const.ByteStringValue.class,
            decodeConst("010100488108cafebabedeadbeef0001"));
        assertEquals("cafebabedeadbeef", HEX.formatHex(c.bytes()));
    }

    @Test
    void decodesRealFormatPair() {
        // (con (pair integer bool) (42, True)) — type [apply, apply, pair, integer, bool]
        var c = assertInstanceOf(UplcAst.Const.ProtoPair.class, decodeConst("0101004bded0a153"));
        assertEquals(BigInteger.valueOf(42), ((UplcAst.Const.IntegerValue) c.fst()).value());
        assertEquals(true, ((UplcAst.Const.BoolValue) c.snd()).value());
    }

    @Test
    void decodesRealFormatString() {
        // (con string "hello")
        var c = assertInstanceOf(UplcAst.Const.StringValue.class,
            decodeConst("01010049010568656c6c6f0001"));
        assertEquals("hello", c.value());
    }

    @Test
    void decodesRealFormatData() {
        // (con data (List [I 1, B #ff])) — Data value is the CBOR bytes (9f0141ffff)
        var c = assertInstanceOf(UplcAst.Const.DataValue.class,
            decodeConst("0101004c01059f0141ffff0001"));
        assertEquals("9f0141ffff", HEX.formatHex(c.cbor()));
    }
}
