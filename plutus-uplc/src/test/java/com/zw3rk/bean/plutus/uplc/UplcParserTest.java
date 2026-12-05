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

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Tests for the textual UPLC parser.
 */
@DisplayName("UplcParser")
class UplcParserTest {

    @Nested
    @DisplayName("Simple terms")
    class SimpleTerms {

        @Test
        @DisplayName("parses a simple lambda")
        void parseLambda() {
            var prog = UplcParser.parse("(program 1.0.0 (lam x x))");
            assertEquals(new UplcAst.Version(1, 0, 0), prog.version());
            assertEquals(
                new UplcAst.Term.Lambda(UplcAst.Name.text("x"), new UplcAst.Term.Variable(UplcAst.Name.text("x"))),
                prog.term());
        }

        @Test
        @DisplayName("parses nested lambdas with application")
        void parseNestedLambdas() {
            var prog = UplcParser.parse("(program 1.0.0 (lam x (lam y [x y])))");
            assertEquals(new UplcAst.Version(1, 0, 0), prog.version());
            // (lam x (lam y (apply x y)))
            var expected = new UplcAst.Term.Lambda(
                UplcAst.Name.text("x"),
                new UplcAst.Term.Lambda(
                    UplcAst.Name.text("y"),
                    new UplcAst.Term.Apply(
                        new UplcAst.Term.Variable(UplcAst.Name.text("x")),
                        new UplcAst.Term.Variable(UplcAst.Name.text("y")))));
            assertEquals(expected, prog.term());
        }

        @Test
        @DisplayName("parses delay and force")
        void parseDelayForce() {
            var prog = UplcParser.parse("(program 1.0.0 (force (delay (con integer 1))))");
            assertEquals(
                new UplcAst.Term.Force(
                    new UplcAst.Term.Delay(
                        new UplcAst.Term.Constant(
                            new UplcAst.Const.IntegerValue(java.math.BigInteger.ONE)))),
                prog.term());
        }

        @Test
        @DisplayName("parses error term")
        void parseError() {
            var prog = UplcParser.parse("(program 1.0.0 (error))");
            assertEquals(new UplcAst.Term.Error(), prog.term());
        }
    }

    @Nested
    @DisplayName("Application")
    class Application {

        @Test
        @DisplayName("parses application of a builtin to two arguments")
        void parseBuiltinApply() {
            var prog = UplcParser.parse(
                "(program 1.0.0 [[(builtin addInteger) (con integer 10)] (con integer 20)])");
            // [[addInteger 10] 20] = Apply(Apply(Builtin(0), Constant(10)), Constant(20))
            var expected = new UplcAst.Term.Apply(
                new UplcAst.Term.Apply(
                    new UplcAst.Term.Builtin(UplcAst.BuiltinFunction.ADD_INTEGER.index()),
                    new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(java.math.BigInteger.TEN))),
                new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(java.math.BigInteger.valueOf(20))));
            assertEquals(expected, prog.term());
        }

        @Test
        @DisplayName("parses left-associative application")
        void parseMultiApplication() {
            // [f x y z] = Apply(Apply(Apply(f, x), y), z)
            var prog = UplcParser.parse(
                "(program 1.0.0 [x y z])");
            assertInstanceOf(UplcAst.Term.Apply.class, prog.term());
            var app = (UplcAst.Term.Apply) prog.term();
            assertInstanceOf(UplcAst.Term.Apply.class, app.function());
            assertEquals(
                new UplcAst.Term.Variable(UplcAst.Name.text("x")),
                ((UplcAst.Term.Apply) app.function()).function());
            assertEquals(
                new UplcAst.Term.Variable(UplcAst.Name.text("y")),
                ((UplcAst.Term.Apply) app.function()).argument());
            assertEquals(
                new UplcAst.Term.Variable(UplcAst.Name.text("z")),
                app.argument());
        }
    }

    @Nested
    @DisplayName("Constants")
    class Constants {

        @Test
        @DisplayName("parses integer constant")
        void parseInteger() {
            var prog = UplcParser.parse("(program 1.0.0 (con integer 42))");
            var c = (UplcAst.Term.Constant) prog.term();
            var iv = (UplcAst.Const.IntegerValue) c.value();
            assertEquals(new java.math.BigInteger("42"), iv.value());
        }

        @Test
        @DisplayName("parses negative integer constant")
        void parseNegativeInteger() {
            var prog = UplcParser.parse("(program 1.0.0 (con integer -42))");
            var c = (UplcAst.Term.Constant) prog.term();
            var iv = (UplcAst.Const.IntegerValue) c.value();
            assertEquals(new java.math.BigInteger("-42"), iv.value());
        }

        @Test
        @DisplayName("parses bytestring constant")
        void parseByteString() {
            var prog = UplcParser.parse("(program 1.0.0 (con bytestring #deadbeef))");
            var c = (UplcAst.Term.Constant) prog.term();
            var bv = (UplcAst.Const.ByteStringValue) c.value();
            assertArrayEquals(new byte[]{(byte) 0xde, (byte) 0xad, (byte) 0xbe, (byte) 0xef}, bv.bytes());
        }

        @Test
        @DisplayName("parses bytestring with 0x prefix")
        void parseByteString0x() {
            var prog = UplcParser.parse("(program 1.0.0 (con bytestring 0xdeadbeef))");
            var c = (UplcAst.Term.Constant) prog.term();
            var bv = (UplcAst.Const.ByteStringValue) c.value();
            assertArrayEquals(new byte[]{(byte) 0xde, (byte) 0xad, (byte) 0xbe, (byte) 0xef}, bv.bytes());
        }

        @Test
        @DisplayName("parses string constant")
        void parseString() {
            var prog = UplcParser.parse("(program 1.0.0 (con string \"hello\"))");
            var c = (UplcAst.Term.Constant) prog.term();
            var sv = (UplcAst.Const.StringValue) c.value();
            assertEquals("hello", sv.value());
        }

        @Test
        @DisplayName("parses bool true")
        void parseBoolTrue() {
            var prog = UplcParser.parse("(program 1.0.0 (con bool True))");
            var c = (UplcAst.Term.Constant) prog.term();
            var bv = (UplcAst.Const.BoolValue) c.value();
            assertTrue(bv.value());
        }

        @Test
        @DisplayName("parses bool false")
        void parseBoolFalse() {
            var prog = UplcParser.parse("(program 1.0.0 (con bool False))");
            var c = (UplcAst.Term.Constant) prog.term();
            var bv = (UplcAst.Const.BoolValue) c.value();
            assertFalse(bv.value());
        }

        @Test
        @DisplayName("parses unit constant")
        void parseUnit() {
            var prog = UplcParser.parse("(program 1.0.0 (con unit ()))");
            var c = (UplcAst.Term.Constant) prog.term();
            assertInstanceOf(UplcAst.Const.UnitValue.class, c.value());
        }
    }

    @Nested
    @DisplayName("Builtins")
    class Builtins {

        @Test
        @DisplayName("parses addInteger with correct index")
        void parseAddInteger() {
            var prog = UplcParser.parse("(program 1.0.0 (builtin addInteger))");
            var b = (UplcAst.Term.Builtin) prog.term();
            assertEquals(UplcAst.BuiltinFunction.ADD_INTEGER.index(), b.index());
        }

        @Test
        @DisplayName("all builtin names map to correct indices")
        void allBuiltinIndices() {
            for (UplcAst.BuiltinFunction bf : UplcAst.BuiltinFunction.values()) {
                String name = builtinName(bf);
                String text = "(program 1.0.0 (builtin " + name + "))";
                if (bf.index() >= UplcAst.BuiltinFunction.FIRST_NON_CANONICAL_INDEX) {
                    // ZD230: the aggregate sentinels are not addressable from the text format.
                    var ex = assertThrows(IllegalArgumentException.class,
                        () -> UplcParser.parse(text), "must refuse by name: " + name);
                    assertTrue(ex.getMessage().contains("unknown builtin: " + name),
                        ex.getMessage());
                    continue;
                }
                var prog = UplcParser.parse(text);
                var b = (UplcAst.Term.Builtin) prog.term();
                assertEquals(bf.index(), b.index(), "wrong index for builtin: " + name);
            }
        }

        // Same mapping as used in the parser
        private static String builtinName(UplcAst.BuiltinFunction b) {
            return switch (b) {
                case ADD_INTEGER                -> "addInteger";
                case SUBTRACT_INTEGER           -> "subtractInteger";
                case MULTIPLY_INTEGER           -> "multiplyInteger";
                case DIVIDE_INTEGER             -> "divideInteger";
                case QUOTIENT_INTEGER           -> "quotientInteger";
                case REMAINDER_INTEGER          -> "remainderInteger";
                case MOD_INTEGER                -> "modInteger";
                case EQUALS_INTEGER             -> "equalsInteger";
                case LESS_THAN_INTEGER          -> "lessThanInteger";
                case LESS_THAN_EQUALS_INTEGER   -> "lessThanEqualsInteger";
                case APPEND_BYTESTRING          -> "appendByteString";
                case CONS_BYTESTRING            -> "consByteString";
                case SLICE_BYTESTRING           -> "sliceByteString";
                case LENGTH_OF_BYTESTRING       -> "lengthOfByteString";
                case INDEX_BYTESTRING           -> "indexByteString";
                case EQUALS_BYTESTRING          -> "equalsByteString";
                case SHA2_256                   -> "sha2_256";
                case SHA3_256                   -> "sha3_256";
                case BLAKE2B_256                -> "blake2b_256";
                case VERIFY_ED25519_SIGNATURE    -> "verifyEd25519Signature";
                case VERIFY_ECDSA_SECP256K1_SIGNATURE -> "verifyEcdsaSecp256k1Signature";
                case VERIFY_SCHNORR_SECP256K1_SIGNATURE -> "verifySchnorrSecp256k1Signature";
                case APPEND_STRING              -> "appendString";
                case EQUALS_STRING              -> "equalsString";
                case ENCODE_UTF8                -> "encodeUtf8";
                case DECODE_UTF8                -> "decodeUtf8";
                case IF_THEN_ELSE               -> "ifThenElse";
                case CHOOSE_UNIT                -> "chooseUnit";
                case TRACE                      -> "trace";
                case FST_PAIR                   -> "fstPair";
                case SND_PAIR                   -> "sndPair";
                case CHOOSE_LIST                -> "chooseList";
                case MK_CONS                    -> "mkCons";
                case HEAD_LIST                  -> "headList";
                case TAIL_LIST                  -> "tailList";
                case NULL_LIST                  -> "nullList";
                case CHOOSE_DATA                -> "chooseData";
                case CONSTR_DATA                -> "constrData";
                case MAP_DATA                   -> "mapData";
                case LIST_DATA                  -> "listData";
                case I_DATA                     -> "iData";
                case B_DATA                     -> "bData";
                case UN_CONSTR_DATA             -> "unConstrData";
                case UN_MAP_DATA                -> "unMapData";
                case UN_LIST_DATA               -> "unListData";
                case UN_I_DATA                  -> "unIData";
                case UN_B_DATA                  -> "unBData";
                case EQUALS_DATA                -> "equalsData";
                case SERIALISE_DATA             -> "serialiseData";
                case MK_PAIR_DATA               -> "mkPairData";
                case MK_NIL_DATA                -> "mkNilData";
                case MK_NIL_PAIR_DATA           -> "mkNilPairData";
                case BLS12_381_G1_ADD           -> "bls12_381_G1_add";
                case BLS12_381_G1_NEG           -> "bls12_381_G1_neg";
                case BLS12_381_G1_SCALAR_MUL    -> "bls12_381_G1_scalarMul";
                case BLS12_381_G1_EQUAL         -> "bls12_381_G1_equal";
                case BLS12_381_G1_HASH_TO_GROUP -> "bls12_381_G1_hashToGroup";
                case BLS12_381_G1_COMPRESS      -> "bls12_381_G1_compress";
                case BLS12_381_G1_UNCOMPRESS    -> "bls12_381_G1_uncompress";
                case BLS12_381_G2_ADD           -> "bls12_381_G2_add";
                case BLS12_381_G2_NEG           -> "bls12_381_G2_neg";
                case BLS12_381_G2_SCALAR_MUL    -> "bls12_381_G2_scalarMul";
                case BLS12_381_G2_EQUAL         -> "bls12_381_G2_equal";
                case BLS12_381_G2_HASH_TO_GROUP -> "bls12_381_G2_hashToGroup";
                case BLS12_381_G2_COMPRESS      -> "bls12_381_G2_compress";
                case BLS12_381_G2_UNCOMPRESS    -> "bls12_381_G2_uncompress";
                case BLS12_381_MILLER_LOOP      -> "bls12_381_millerLoop";
                case BLS12_381_MUL_ML_RESULT    -> "bls12_381_mulMlResult";
                case BLS12_381_FINAL_VERIFY     -> "bls12_381_finalVerify";
                case BYTE_STRING_TO_INTEGER     -> "byteStringToInteger";
                case INTEGER_TO_BYTE_STRING     -> "integerToByteString";
                case KECCAK_256                 -> "keccak_256";
                case BLAKE2B_224                -> "blake2b_224";
                case BLS12_381_G1_ADD_AGGREGATE -> "bls12_381_G1_add_aggregate";
                case BLS12_381_G2_ADD_AGGREGATE -> "bls12_381_G2_add_aggregate";
                case BLS12_381_G1_VERIFY_AGGREGATE -> "bls12_381_G1_verify_aggregate";
                case BLS12_381_G2_VERIFY_AGGREGATE -> "bls12_381_G2_verify_aggregate";
                case BLS12_381_GG_VERIFY_AGGREGATE -> "bls12_381_GG_verify_aggregate";
                case AND_BYTE_STRING            -> "andByteString";
                case OR_BYTE_STRING             -> "orByteString";
                case XOR_BYTE_STRING            -> "xorByteString";
                case COMPLEMENT_BYTE_STRING     -> "complementByteString";
                case READ_BIT                   -> "readBit";
                case WRITE_BITS                 -> "writeBits";
                case REPLICATE_BYTE             -> "replicateByte";
                case SHIFT_BYTE_STRING          -> "shiftByteString";
                case ROTATE_BYTE_STRING         -> "rotateByteString";
                case COUNT_SET_BITS             -> "countSetBits";
                case FIND_FIRST_SET_BIT         -> "findFirstSetBit";
                case EXP_MOD_INTEGER            -> "expModInteger";
                case RIPEMD_160                 -> "ripemd_160";
                case LESS_THAN_BYTESTRING       -> "lessThanByteString";
                case LESS_THAN_EQUALS_BYTESTRING -> "lessThanEqualsByteString";
                case DROP_LIST                   -> "dropList";
                case LENGTH_OF_ARRAY            -> "lengthOfArray";
                case LIST_TO_ARRAY              -> "listToArray";
                case INDEX_ARRAY                -> "indexArray";
                case BLS12_381_G1_MULTI_SCALAR_MUL -> "bls12_381_G1_multiScalarMul";
                case BLS12_381_G2_MULTI_SCALAR_MUL -> "bls12_381_G2_multiScalarMul";
                case INSERT_COIN                -> "insertCoin";
                case LOOKUP_COIN                -> "lookupCoin";
                case UNION_VALUE                -> "unionValue";
                case VALUE_CONTAINS             -> "valueContains";
                case VALUE_DATA                 -> "valueData";
                case UN_VALUE_DATA              -> "unValueData";
                case SCALE_VALUE                -> "scaleValue";
                case MULTI_INDEX_ARRAY -> "multiIndexArray";
                case POLICIES -> "policies";
                case ASSET_COUNT -> "assetCount";
                case KEEP_POLICIES -> "keepPolicies";
                case DROP_POLICIES -> "dropPolicies";
            };
        }
    }

    @Nested
    @DisplayName("Constructors")
    class Constructors {

        @Test
        @DisplayName("parses constructor with two integer fields")
        void parseConstr() {
            var prog = UplcParser.parse(
                "(program 1.1.0 (constr 0 (con integer 1) (con integer 2)))");
            var constr = (UplcAst.Term.Constr) prog.term();
            assertEquals(java.math.BigInteger.ZERO, constr.tag());
            assertEquals(2, constr.fields().size());
            assertEquals(
                new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(new java.math.BigInteger("1"))),
                constr.fields().get(0));
            assertEquals(
                new UplcAst.Term.Constant(new UplcAst.Const.IntegerValue(new java.math.BigInteger("2"))),
                constr.fields().get(1));
        }

        @Test
        @DisplayName("parses empty constructor")
        void parseEmptyConstr() {
            var prog = UplcParser.parse("(program 1.1.0 (constr 5))");
            var constr = (UplcAst.Term.Constr) prog.term();
            assertEquals(java.math.BigInteger.valueOf(5), constr.tag());
            assertTrue(constr.fields().isEmpty());
        }
    }

    @Nested
    @DisplayName("De Bruijn indices")
    class DeBruijn {

        @Test
        @DisplayName("parses numeric variables as de Bruijn indices")
        void parseDeBruijn() {
            var prog = UplcParser.parse("(program 1.0.0 (lam x 1))");
            var lam = (UplcAst.Term.Lambda) prog.term();
            assertEquals(UplcAst.Name.text("x"), lam.name());
            var var = (UplcAst.Term.Variable) lam.body();
            assertTrue(var.name().isDeBruijn());
            assertEquals(1, var.name().deBruijnIndex());
        }

        @Test
        @DisplayName("parses higher de Bruijn indices")
        void parseDeBruijn2() {
            var prog = UplcParser.parse("(program 1.0.0 (lam x 2))");
            var lam = (UplcAst.Term.Lambda) prog.term();
            var var = (UplcAst.Term.Variable) lam.body();
            assertTrue(var.name().isDeBruijn());
            assertEquals(2, var.name().deBruijnIndex());
        }
    }

    @Nested
    @DisplayName("Comments")
    class Comments {

        @Test
        @DisplayName("ignores line comments")
        void ignoreComments() {
            var prog = UplcParser.parse(
                "(program 1.0.0 -- this is a comment\n (con integer 42))");
            var c = (UplcAst.Term.Constant) prog.term();
            var iv = (UplcAst.Const.IntegerValue) c.value();
            assertEquals(new java.math.BigInteger("42"), iv.value());
        }

        @Test
        @DisplayName("ignores comments at end of line")
        void ignoreEndOfLineComment() {
            var prog = UplcParser.parse(
                "(program 1.0.0 (con integer 5)) -- trailing comment");
            var c = (UplcAst.Term.Constant) prog.term();
            var iv = (UplcAst.Const.IntegerValue) c.value();
            assertEquals(new java.math.BigInteger("5"), iv.value());
        }
    }

    @Nested
    @DisplayName("Complex programs")
    class Complex {

        @Test
        @DisplayName("parses factorial-style program with nested structures")
        void parseComplexFactorial() {
            var prog = UplcParser.parse(
                "(program 1.0.0\n" +
                "  [\n" +
                "    (lam\n" +
                "      i\n" +
                "      [\n" +
                "        [(force (delay (lam f [f i])))\n" +
                "         (builtin multiplyInteger)]\n" +
                "        (con integer 1)\n" +
                "      ]\n" +
                "    )\n" +
                "    (con integer 4)\n" +
                "  ]\n" +
                ")");
            assertInstanceOf(UplcAst.Term.Apply.class, prog.term());
        }

        @Test
        @DisplayName("parses program with mixed constructs")
        void parseMixedConstructs() {
            var prog = UplcParser.parse(
                "(program 1.0.0\n" +
                "  [[(builtin addInteger) (con integer 10)]\n" +
                "   (force (delay (con integer 5)))]\n" +
                ")");
            assertInstanceOf(UplcAst.Term.Apply.class, prog.term());
        }
    }

    @Nested
    @DisplayName("Error handling")
    class Errors {

        @Test
        @DisplayName("throws on empty input")
        void throwsOnEmpty() {
            assertThrows(IllegalArgumentException.class,
                () -> UplcParser.parse(""));
        }

        @Test
        @DisplayName("throws on missing closing paren")
        void throwsOnMissingParen() {
            assertThrows(IllegalArgumentException.class,
                () -> UplcParser.parse("(program 1.0.0 (con integer 42)"));
        }

        @Test
        @DisplayName("throws on unknown builtin")
        void throwsOnUnknownBuiltin() {
            assertThrows(IllegalArgumentException.class,
                () -> UplcParser.parse("(program 1.0.0 (builtin unknownBuiltin))"));
        }

        @Test
        @DisplayName("throws on invalid version format")
        void throwsOnInvalidVersion() {
            assertThrows(IllegalArgumentException.class,
                () -> UplcParser.parse("(program 1.0 (con integer 1))"));
        }

        @Test
        @DisplayName("throws with position info")
        void throwsWithPositionInfo() {
            var ex = assertThrows(IllegalArgumentException.class,
                () -> UplcParser.parse("(program 1.0.0 (con integer abc))"));
            assertTrue(ex.getMessage().contains("line"), "error should contain position info");
        }
    }

    @Nested
    @DisplayName("Version parsing")
    class VersionParsing {

        @Test
        @DisplayName("parses version 1.0.0")
        void parseV1_0_0() {
            var prog = UplcParser.parse("(program 1.0.0 (con unit ()))");
            assertEquals(new UplcAst.Version(1, 0, 0), prog.version());
        }

        @Test
        @DisplayName("parses version 1.1.0")
        void parseV1_1_0() {
            var prog = UplcParser.parse("(program 1.1.0 (con unit ()))");
            assertEquals(new UplcAst.Version(1, 1, 0), prog.version());
        }
    }
}
