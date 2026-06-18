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

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Recursive-descent parser for the textual UPLC format.
 *
 * <p>Grammar:
 * <pre>{@code
 *   program    = "(" "program" version term ")"
 *   term       = "(" ( "lam" name term
 *                    | "con" type-name literal
 *                    | "builtin" name
 *                    | "delay" term
 *                    | "force" term
 *                    | "error" ")"
 *                    | "constr" integer term* ")"
 *                    | "case" term term* ")" )
 *              | "[" term+ "]"
 *              | name
 *              | integer-literal        (de Bruijn index)
 *   version    = integer "." integer "." integer
 *   type-name  = "integer" | "bytestring" | "string" | "bool" | "unit"
 *              | "data" | "list" | "pair"
 *              | "bls12_381_G1_element" | "bls12_381_G2_element"
 *              | "bls12_381_MlResult"
 *   literal    = integer | "#" hex | "\"" chars "\"" | "True" | "False" | "()"
 *   name       = alpha (alpha | digit | "_" | "'" | "-")*
 * }</pre>
 *
 * <p>Application {@code [f x y]} is left-associative: {@code Apply(Apply(f, x), y)}.
 * C-style {@code --} line comments are skipped.
 */
public final class UplcParser {

    private UplcParser() {}

    // ---- Token types ---------------------------------------------------------
    private enum TokenType {
        LPAREN, RPAREN, LBRACKET, RBRACKET,
        PROGRAM, LAM, CON, BUILTIN, DELAY, FORCE, ERROR, CONSTR, CASE,
        INTEGER_LITERAL, BYTESTRING_LITERAL, STRING_LITERAL,
        BOOL_LITERAL, UNIT_LITERAL, VERSION, NAME, EOF
    }

    private record Token(TokenType type, String text, int position) {
        boolean is(TokenType t) { return type == t; }
    }

    // ---- Builtin name → index map --------------------------------------------
    private static final Map<String, Integer> BUILTIN_INDEX = new HashMap<>();

    static {
        for (UplcAst.BuiltinFunction b : UplcAst.BuiltinFunction.values()) {
            BUILTIN_INDEX.put(builtinName(b), b.index());
        }
    }

    /** The canonical UPLC textual name of a builtin (e.g. {@code addInteger},
     *  {@code bls12_381_G1_add}) — matches the cost-model JSON keys. */
    static String builtinName(UplcAst.BuiltinFunction b) {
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
            case RIPEMD_160                 -> "ripemd_160";
            case LESS_THAN_BYTESTRING       -> "lessThanByteString";
            case LESS_THAN_EQUALS_BYTESTRING -> "lessThanEqualsByteString";
            case DROP_LIST                   -> "dropList";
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
        };
    }

    // ---- Public API ----------------------------------------------------------

    /**
     * Parse a textual UPLC program string into an {@link UplcAst.Program}.
     *
     * @param text the source text
     * @return the parsed program
     * @throws IllegalArgumentException on parse error with position info
     */
    public static UplcAst.Program parse(String text) {
        var parser = new State(text);
        var program = parser.parseProgram();
        parser.expect(TokenType.EOF);
        return program;
    }

    // ---- Parser state --------------------------------------------------------

    private static final class State {
        private final String input;
        private int pos;
        private int line = 1;
        private int col = 1;
        private Token current;
        private UplcAst.Version programVersion;

        State(String input) {
            this.input = input;
            advance(); // prime first token
        }

        // ---- Tokenizer -------------------------------------------------------

        private void advance() {
            skipWhitespaceAndComments();
            if (pos >= input.length()) {
                current = new Token(TokenType.EOF, "", pos);
                return;
            }
            int start = pos;
            char c = input.charAt(pos);

            switch (c) {
                case '(' -> {
                    pos++; col++;
                    if (pos < input.length() && input.charAt(pos) == ')') {
                        pos++; col++;
                        current = new Token(TokenType.UNIT_LITERAL, "()", start);
                    } else {
                        current = new Token(TokenType.LPAREN, "(", start);
                    }
                }
                case ')' -> { pos++; col++; current = new Token(TokenType.RPAREN, ")", start); }
                case '[' -> { pos++; col++; current = new Token(TokenType.LBRACKET, "[", start); }
                case ']' -> { pos++; col++; current = new Token(TokenType.RBRACKET, "]", start); }

                case '"' -> {
                    pos++; col++;
                    int stringStart = pos;
                    while (pos < input.length() && input.charAt(pos) != '"') {
                        char ch = input.charAt(pos);
                        if (ch == '\\' && pos + 1 < input.length()) pos++;
                        pos++; col++;
                    }
                    if (pos >= input.length()) throw error("unterminated string literal");
                    String str = unescape(input.substring(stringStart, pos));
                    pos++; col++; // closing quote
                    current = new Token(TokenType.STRING_LITERAL, str, start);
                }

                case '#' -> {
                    pos++; col++;
                    int hexStart = pos;
                    while (pos < input.length() && isHexDigit(input.charAt(pos))) {
                        pos++; col++;
                    }
                    String hex = input.substring(hexStart, pos);
                    if (!hex.isEmpty() && hex.length() % 2 != 0) throw error("hex literal must have even number of digits: " + hex);
                    current = new Token(TokenType.BYTESTRING_LITERAL, hex, start);
                }

                case '0' -> {
                    if (pos + 1 < input.length() && input.charAt(pos + 1) == 'x') {
                        pos += 2; col += 2;
                        int hexStart = pos;
                        while (pos < input.length() && isHexDigit(input.charAt(pos))) {
                            pos++; col++;
                        }
                        String hex = input.substring(hexStart, pos);
                        if (hex.isEmpty()) throw error("empty hex literal after 0x");
                        if (hex.length() % 2 != 0) throw error("hex literal must have even digits: " + hex);
                        current = new Token(TokenType.BYTESTRING_LITERAL, hex, start);
                    } else {
                        readNumberOrVersion(start);
                    }
                }

                default -> {
                    if (isDigit(c) || ((c == '-' || c == '+') && pos + 1 < input.length() && isDigit(input.charAt(pos + 1)))) {
                        readNumberOrVersion(start);
                    } else if (isNameStart(c) || c == '-') {
                        readNameOrKeyword(start);
                    } else {
                        throw error("unexpected character '" + c + "'");
                    }
                }
            }
        }

        private void skipWhitespaceAndComments() {
            while (pos < input.length()) {
                char c = input.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == ',') {
                    if (c == '\n') { line++; col = 1; }
                    else col++;
                    pos++;
                } else if (c == '-' && pos + 1 < input.length() && input.charAt(pos + 1) == '-') {
                    pos += 2; col += 2;
                    while (pos < input.length() && input.charAt(pos) != '\n') {
                        pos++; col++;
                    }
                } else {
                    break;
                }
            }
        }

        private void readNumberOrVersion(int start) {
            int numStart = pos;
            if (pos < input.length() && (input.charAt(pos) == '-' || input.charAt(pos) == '+')) {
                pos++; col++;
            }
            while (pos < input.length() && isDigit(input.charAt(pos))) {
                pos++; col++;
            }
            // Try version: digits.digits.digits
            int savedPos = pos, savedLine = line, savedCol = col;
            if (pos < input.length() && input.charAt(pos) == '.') {
                pos++; col++;
                if (pos < input.length() && isDigit(input.charAt(pos))) {
                    while (pos < input.length() && isDigit(input.charAt(pos))) { pos++; col++; }
                    if (pos < input.length() && input.charAt(pos) == '.') {
                        pos++; col++;
                        if (pos < input.length() && isDigit(input.charAt(pos))) {
                            while (pos < input.length() && isDigit(input.charAt(pos))) { pos++; col++; }
                            current = new Token(TokenType.VERSION, input.substring(start, pos), start);
                            return;
                        }
                    }
                }
                // Not a version, backtrack
                pos = savedPos; line = savedLine; col = savedCol;
            }
            current = new Token(TokenType.INTEGER_LITERAL, input.substring(start, pos), start);
        }

        private void readNameOrKeyword(int start) {
            // Read full name: alpha (alpha|digit|_|'|-)*
            // The first character is already confirmed (or we start with '-')
            if (pos < input.length() && input.charAt(pos) == '-') {
                pos++; col++;
            }
            while (pos < input.length() && isNameChar(input.charAt(pos))) {
                pos++; col++;
            }
            String text = input.substring(start, pos);
            TokenType type = keywordType(text);
            current = new Token(type, text, start);
        }

        private static TokenType keywordType(String text) {
            return switch (text) {
                case "program"  -> TokenType.PROGRAM;
                case "lam"      -> TokenType.LAM;
                case "con"      -> TokenType.CON;
                case "builtin"  -> TokenType.BUILTIN;
                case "delay"    -> TokenType.DELAY;
                case "force"    -> TokenType.FORCE;
                case "error"    -> TokenType.ERROR;
                case "constr"   -> TokenType.CONSTR;
                case "case"     -> TokenType.CASE;
                case "True"     -> TokenType.BOOL_LITERAL;
                case "False"    -> TokenType.BOOL_LITERAL;
                default         -> TokenType.NAME;
            };
        }

        // ---- Char classification ----------------------------------------------

        private static boolean isDigit(char c) { return c >= '0' && c <= '9'; }

        private static boolean isHexDigit(char c) {
            return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
        }

        private static boolean isNameStart(char c) {
            return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '_';
        }

        private static boolean isNameChar(char c) {
            return isNameStart(c) || isDigit(c) || c == '\'' || c == '-';
        }

        // ---- String helpers ---------------------------------------------------

        // Haskell named control escapes (the multi-letter abbreviations; the
        // 0x07-0x0D codes use the single-letter \a \b \t \n \v \f \r instead).
        private static final java.util.Map<String, Integer> NAMED_ESCAPES = namedEscapes();

        private static java.util.Map<String, Integer> namedEscapes() {
            String[] n = {"NUL", "SOH", "STX", "ETX", "EOT", "ENQ", "ACK",
                null, null, null, null, null, null, null, "SO", "SI", "DLE",
                "DC1", "DC2", "DC3", "DC4", "NAK", "SYN", "ETB", "CAN", "EM",
                "SUB", "ESC", "FS", "GS", "RS", "US"};
            var m = new java.util.HashMap<String, Integer>();
            for (int i = 0; i < n.length; i++) if (n[i] != null) m.put(n[i], i);
            m.put("DEL", 0x7F);
            m.put("SP", 0x20);
            return m;
        }

        /** Decode the Haskell-style escapes in a UPLC string literal: \\ \" \',
         *  the single-letter controls \a \b \f \n \r \t \v, decimal (\NNN) / hex
         *  (\xHH..) / octal (\o..) numeric escapes giving full Unicode codepoints,
         *  the named controls (\NUL..\US, \DEL, \SP), and the empty separator \&. */
        private static String unescape(String s) {
            if (!s.contains("\\")) return s;
            var sb = new StringBuilder(s.length());
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c != '\\' || i + 1 >= s.length()) { sb.append(c); continue; }
                char esc = s.charAt(++i);
                switch (esc) {
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'a' -> sb.append('\u0007');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'v' -> sb.append('\u000B');
                    case '"' -> sb.append('"');
                    case '\'' -> sb.append('\'');
                    case '\\' -> sb.append('\\');
                    case '&' -> { /* empty separator — produces nothing */ }
                    case '0', '1', '2', '3', '4', '5', '6', '7', '8', '9' -> {
                        int start = i;
                        while (i < s.length() && isDigit(s.charAt(i))) i++;
                        sb.appendCodePoint(Integer.parseInt(s.substring(start, i)));
                        i--;
                    }
                    case 'x' -> {
                        int start = i + 1, j = start;
                        while (j < s.length() && Character.digit(s.charAt(j), 16) >= 0) j++;
                        if (j > start) { sb.appendCodePoint(Integer.parseInt(s.substring(start, j), 16)); i = j - 1; }
                        else sb.append(esc);
                    }
                    case 'o' -> {
                        int start = i + 1, j = start;
                        while (j < s.length() && isOctDigit(s.charAt(j))) j++;
                        if (j > start) { sb.appendCodePoint(Integer.parseInt(s.substring(start, j), 8)); i = j - 1; }
                        else sb.append(esc);
                    }
                    default -> {
                        // Multi-letter named control escape (maximal munch: 3 then 2 chars).
                        Integer cp = null;
                        int len = 0;
                        for (int l = 3; l >= 2; l--) {
                            if (i + l <= s.length()) {
                                Integer v = NAMED_ESCAPES.get(s.substring(i, i + l));
                                if (v != null) { cp = v; len = l; break; }
                            }
                        }
                        if (cp != null) { sb.appendCodePoint(cp); i += len - 1; }
                        else sb.append(esc);
                    }
                }
            }
            return sb.toString();
        }

        private static boolean isOctDigit(char c) {
            return c >= '0' && c <= '7';
        }

        private static byte[] hexToBytes(String hex) {
            int len = hex.length();
            byte[] bytes = new byte[len / 2];
            for (int i = 0; i < len; i += 2) {
                bytes[i / 2] = (byte) ((Character.digit(hex.charAt(i), 16) << 4)
                                     + Character.digit(hex.charAt(i + 1), 16));
            }
            return bytes;
        }

        private static boolean isAllZero(byte[] bytes, int fromIndex) {
            for (int i = fromIndex; i < bytes.length; i++) {
                if (bytes[i] != 0) return false;
            }
            return true;
        }

        // ---- Error reporting --------------------------------------------------

        private IllegalArgumentException error(String msg) {
            return new IllegalArgumentException(
                String.format("at line %d, column %d (pos %d): %s", line, col, pos, msg));
        }

        // ---- Parser helpers ---------------------------------------------------

        void expect(TokenType type) {
            if (current.type != type) {
                throw error("expected " + type + " but found " + current.type
                    + (current.text.isEmpty() ? "" : " '" + current.text + "'"));
            }
            advance();
        }

        boolean accept(TokenType type) {
            if (current.type == type) {
                advance();
                return true;
            }
            return false;
        }

        // ---- Recursive-descent parser ------------------------------------------

        UplcAst.Program parseProgram() {
            expect(TokenType.LPAREN);
            expect(TokenType.PROGRAM);
            Token verTok = current;
            expect(TokenType.VERSION);
            UplcAst.Version version = parseVersion(verTok.text);
            this.programVersion = version;
            UplcAst.Term term = parseTerm();
            expect(TokenType.RPAREN);
            return new UplcAst.Program(version, term);
        }

        private static UplcAst.Version parseVersion(String text) {
            String[] parts = text.split("\\.");
            if (parts.length != 3) throw new IllegalArgumentException("invalid version: " + text);
            return new UplcAst.Version(
                Integer.parseInt(parts[0]),
                Integer.parseInt(parts[1]),
                Integer.parseInt(parts[2]));
        }

        UplcAst.Term parseTerm() {
            return switch (current.type) {
                case LPAREN   -> parseParenTerm();
                case LBRACKET -> parseApplication();
                case NAME, BOOL_LITERAL, UNIT_LITERAL,
                     INTEGER_LITERAL, BYTESTRING_LITERAL, STRING_LITERAL -> parseVariable();
                default -> throw error("unexpected token: " + current.type);
            };
        }

        private UplcAst.Term parseParenTerm() {
            expect(TokenType.LPAREN);
            return switch (current.type) {
                case LAM     -> parseLambda();
                case CON     -> parseConstant();
                case BUILTIN -> parseBuiltin();
                case DELAY   -> parseDelay();
                case FORCE   -> parseForce();
                case ERROR   -> parseError();
                case CONSTR  -> parseConstr();
                case CASE    -> parseCase();
                case NAME    -> {
                    // Could be type-name used directly: (integer 42)
                    if (isTypeKeyword(current.text)) {
                        yield parseConstant();
                    }
                    throw error("unexpected name in parenthesized term: " + current.text);
                }
                default      -> throw error("unexpected token in parenthesized term: " + current.type);
            };
        }

        private static boolean isTypeKeyword(String s) {
            return switch (s) {
                case "integer", "bytestring", "string", "bool", "unit",
                     "data", "list", "pair",
                     "bls12_381_G1_element", "bls12_381_G2_element",
                     "bls12_381_MlResult" -> true;
                default -> false;
            };
        }

        private UplcAst.Term parseLambda() {
            expect(TokenType.LAM);
            Token nameTok = current;
            expect(TokenType.NAME);
            UplcAst.Name name = UplcAst.Name.text(nameTok.text);
            UplcAst.Term body = parseTerm();
            expect(TokenType.RPAREN);
            return new UplcAst.Term.Lambda(name, body);
        }

        private UplcAst.Term parseConstant() {
            // Either (con <type> <value>) or a type keyword used in place of 'con'
            if (current.is(TokenType.CON)) {
                advance();
            }
            // Handle compound type annotations like (con (list (pair bool string)) ...)
            // or (con (array integer) [...])
            if (current.is(TokenType.LPAREN)) {
                String compoundType = parseCompoundTypeAnnotation();
                return parseTypedValue(compoundType);
            }
            // Now the current token is the type name
            Token typeTok = current;
            if (!current.is(TokenType.NAME) && !current.is(TokenType.INTEGER_LITERAL)
                && !current.is(TokenType.BOOL_LITERAL) && !current.is(TokenType.STRING_LITERAL)
                && !current.is(TokenType.BYTESTRING_LITERAL) && !current.is(TokenType.UNIT_LITERAL)) {
                throw error("expected type name but got " + current.type);
            }
            String typeName = typeTok.text;
            advance();

            UplcAst.Const value = switch (typeName) {
                case "integer" -> {
                    Token lit = current;
                    expect(TokenType.INTEGER_LITERAL);
                    yield new UplcAst.Const.IntegerValue(new BigInteger(lit.text));
                }
                case "bytestring" -> {
                    Token lit = current;
                    expect(TokenType.BYTESTRING_LITERAL);
                    yield new UplcAst.Const.ByteStringValue(hexToBytes(lit.text));
                }
                case "string" -> {
                    Token lit = current;
                    expect(TokenType.STRING_LITERAL);
                    yield new UplcAst.Const.StringValue(lit.text);
                }
                case "bool" -> {
                    Token lit = current;
                    expect(TokenType.BOOL_LITERAL);
                    yield new UplcAst.Const.BoolValue("True".equals(lit.text));
                }
                case "unit" -> {
                    expect(TokenType.UNIT_LITERAL);
                    yield new UplcAst.Const.UnitValue();
                }
                case "data" -> {
                    yield parseDataValue();
                }
                case "value" -> {
                    yield parseValueLiteral();
                }
                case "bls12_381_G1_element" -> {
                    Token lit = current;
                    expect(TokenType.BYTESTRING_LITERAL);
                    if (input.charAt(lit.position) == '#') throw error("BLS12-381 G1 element: must use 0x prefix, not #");
                    byte[] bytes = hexToBytes(lit.text);
                    if (bytes.length != 48) throw error("BLS12-381 G1 element must be 48 bytes, got " + bytes.length);
                    int topBits = bytes[0] & 0xC0;
                    if (topBits != 0xC0 && topBits != 0x80)
                        throw error("BLS12-381 G1 element: invalid compression/zero bits");
                    if (topBits == 0xC0) {
                        if ((bytes[0] & 0x20) != 0) throw error("BLS12-381 G1 element: sign bit set on infinity encoding");
                        if (!isAllZero(bytes, 1)) throw error("BLS12-381 G1 element: non-zero data in infinity encoding");
                    }
                    // Full validation via blst (CIP-0381): the bytes must encode a
                    // point on the curve AND in the prime-order subgroup G1. An
                    // off-curve or out-of-subgroup literal is a parse error.
                    byte[] g1Canonical;
                    try {
                        g1Canonical = com.zw3rk.bean.crypto.sodium.Bls12381.g1Uncompress(bytes);
                    } catch (RuntimeException e) {
                        throw error("BLS12-381 G1 element: " + e.getMessage());
                    }
                    yield new UplcAst.Const.Bls12_381_G1_Element(g1Canonical);
                }
                case "bls12_381_G2_element" -> {
                    Token lit = current;
                    expect(TokenType.BYTESTRING_LITERAL);
                    if (input.charAt(lit.position) == '#') throw error("BLS12-381 G2 element: must use 0x prefix, not #");
                    byte[] bytes = hexToBytes(lit.text);
                    if (bytes.length != 96) throw error("BLS12-381 G2 element must be 96 bytes, got " + bytes.length);
                    int topBits = bytes[0] & 0xC0;
                    if (topBits != 0xC0 && topBits != 0x80)
                        throw error("BLS12-381 G2 element: invalid compression/zero bits");
                    if (topBits == 0xC0) {
                        if ((bytes[0] & 0x20) != 0) throw error("BLS12-381 G2 element: sign bit set on infinity encoding");
                        if (!isAllZero(bytes, 1)) throw error("BLS12-381 G2 element: non-zero data in infinity encoding");
                    }
                    // Full validation via blst (CIP-0381): on-curve AND in subgroup G2.
                    byte[] g2Canonical;
                    try {
                        g2Canonical = com.zw3rk.bean.crypto.sodium.Bls12381.g2Uncompress(bytes);
                    } catch (RuntimeException e) {
                        throw error("BLS12-381 G2 element: " + e.getMessage());
                    }
                    yield new UplcAst.Const.Bls12_381_G2_Element(g2Canonical);
                }
                default -> throw error("unsupported constant type: " + typeName);
            };
            expect(TokenType.RPAREN);
            return new UplcAst.Term.Constant(value);
        }

        /** Skip a compound type annotation like (list (pair bool string)) or (array integer).
         *  Enters with current pointing at the LPAREN that starts the type.
         *  Returns with current pointing at the first token after the type's closing paren. */
        private void skipCompoundType() {
            parseCompoundTypeAnnotation(); // parse but discard
        }

        /** Parse a compound type annotation like (array bool) or (pair integer (pair bool unit)).
         *  Returns the element type as a simple string for display purposes. */
        private String parseCompoundTypeAnnotation() {
            expect(TokenType.LPAREN);
            StringBuilder sb = new StringBuilder();
            int depth = 1;
            while (depth > 0 && !current.is(TokenType.EOF)) {
                if (current.is(TokenType.LPAREN)) {
                    sb.append('(');
                    depth++;
                    advance();
                } else if (current.is(TokenType.RPAREN)) {
                    depth--;
                    if (depth > 0) sb.append(')');
                    if (depth > 0) advance();
                } else if (current.is(TokenType.NAME)) {
                    if (!sb.isEmpty() && sb.charAt(sb.length() - 1) != '(') sb.append(' ');
                    sb.append(current.text);
                    advance();
                } else {
                    advance();
                }
            }
            advance(); // consume final RPAREN
            return sb.toString().trim();
        }

        /** Parse a typed value when the type annotation was compound (parsed).
         *  Validates element types against the compound type annotation. */
        private UplcAst.Term parseTypedValue(String compoundType) {
            UplcAst.Const value;
            if (current.is(TokenType.LBRACKET)) {
                value = parseListLiteral();
                // Validate array/list element types
                if (compoundType != null && compoundType.startsWith("array ")) {
                    String elemType = compoundType.substring(6).trim(); // "bool" from "array bool"
                    checkListElements(value, elemType);
                    // Array (CIP-138) is a distinct constant type from list.
                    value = new UplcAst.Const.ProtoArray(((UplcAst.Const.ProtoList) value).elements());
                } else if (compoundType != null && compoundType.startsWith("list ")) {
                    String elemType = compoundType.substring(5).trim();
                    checkListElements(value, elemType);
                }
            } else if (current.is(TokenType.LPAREN)) {
                value = parseCompoundLiteral();
                // Validate pair element types
                if (compoundType != null && compoundType.startsWith("pair ")) {
                    checkPairElements(value, compoundType);
                }
            } else if (current.is(TokenType.INTEGER_LITERAL)) {
                Token lit = current; advance();
                value = new UplcAst.Const.IntegerValue(new BigInteger(lit.text));
            } else if (current.is(TokenType.BOOL_LITERAL)) {
                Token lit = current; advance();
                value = new UplcAst.Const.BoolValue("True".equals(lit.text));
            } else if (current.is(TokenType.STRING_LITERAL)) {
                Token lit = current; advance();
                value = new UplcAst.Const.StringValue(lit.text);
            } else if (current.is(TokenType.BYTESTRING_LITERAL)) {
                Token lit = current; advance();
                value = new UplcAst.Const.ByteStringValue(hexToBytes(lit.text));
            } else if (current.is(TokenType.UNIT_LITERAL)) {
                advance();
                value = new UplcAst.Const.UnitValue();
            } else {
                throw error("expected value but got " + current.type);
            }
            expect(TokenType.RPAREN);
            return new UplcAst.Term.Constant(value);
        }

        /** Check that list elements match the expected element type. */
        private void checkListElements(UplcAst.Const value, String expectedType) {
            if (!(value instanceof UplcAst.Const.ProtoList list)) return;
            for (var elem : list.elements()) {
                boolean ok = switch (expectedType) {
                    case "bool" -> elem instanceof UplcAst.Const.BoolValue;
                    case "integer" -> elem instanceof UplcAst.Const.IntegerValue;
                    case "bytestring" -> elem instanceof UplcAst.Const.ByteStringValue;
                    case "string" -> elem instanceof UplcAst.Const.StringValue;
                    case "unit" -> elem instanceof UplcAst.Const.UnitValue;
                    case "data" -> elem instanceof UplcAst.Const.DataValue;
                    default -> true; // assume ok for unknown types
                };
                if (!ok) throw error("expected element of type " + expectedType
                    + " but got " + elem.getClass().getSimpleName().replace("$", ""));
            }
        }

        /** Check that pair elements match the expected pair type. */
        private void checkPairElements(UplcAst.Const value, String compoundType) {
            if (!(value instanceof UplcAst.Const.ProtoPair pair)) return;
            String inner = compoundType.startsWith("(") ?
                compoundType.substring(1, compoundType.length() - 1) : compoundType.substring(5).trim();
            inner = inner.startsWith("pair ") ? inner.substring(5).trim() : inner.trim();
            // Parse first type and remainder
            int parenIdx = inner.indexOf('(');
            String firstType;
            String rest;
            if (parenIdx >= 0) {
                firstType = inner.substring(0, parenIdx).trim();
                rest = inner.substring(parenIdx);
            } else {
                // Simple pair: "type1 type2" — split on space
                int spaceIdx = inner.indexOf(' ');
                if (spaceIdx >= 0) {
                    firstType = inner.substring(0, spaceIdx).trim();
                    rest = inner.substring(spaceIdx + 1).trim();
                } else {
                    firstType = inner;
                    rest = "";
                }
            }
            // Check first element
            checkElementType(pair.fst(), firstType);
            // Check second element if nested pair
            if (rest.startsWith("(pair")) {
                checkPairElements(pair.snd(), rest);
            } else if (!rest.isEmpty()) {
                checkElementType(pair.snd(), rest);
            }
        }

        private void checkElementType(UplcAst.Const elem, String expectedType) {
            boolean ok = switch (expectedType) {
                case "bool" -> elem instanceof UplcAst.Const.BoolValue;
                case "integer" -> elem instanceof UplcAst.Const.IntegerValue;
                case "bytestring" -> elem instanceof UplcAst.Const.ByteStringValue;
                case "string" -> elem instanceof UplcAst.Const.StringValue;
                case "unit" -> elem instanceof UplcAst.Const.UnitValue;
                case "data" -> elem instanceof UplcAst.Const.DataValue;
                default -> true;
            };
            if (!ok) throw error("expected element of type " + expectedType
                + " but got " + elem.getClass().getSimpleName().replace("$", ""));
        }

        /** Parse a multi-asset Value literal (CIP-153):
         *  {@code [(#policy, [(#token, qty), ...]), ...]}. Validated + canonicalized:
         *  currency/token keys must be &le; 32 bytes and quantities must lie in
         *  [-2^127, 2^127-1] (else a parse error); duplicate keys are merged
         *  (quantities summed); zero quantities and empty inner maps are dropped;
         *  keys are sorted (TreeMap). */
        private UplcAst.Const parseValueLiteral() {
            final java.math.BigInteger qMax = java.math.BigInteger.ONE.shiftLeft(127).subtract(java.math.BigInteger.ONE);
            final java.math.BigInteger qMin = java.math.BigInteger.ONE.shiftLeft(127).negate();
            var assets =
                new java.util.TreeMap<String, java.util.SortedMap<String, BigInteger>>();
            expect(TokenType.LBRACKET);
            while (!current.is(TokenType.RBRACKET) && !current.is(TokenType.EOF)) {
                expect(TokenType.LPAREN);
                Token policyTok = current;
                expect(TokenType.BYTESTRING_LITERAL);
                byte[] policy = hexToBytes(policyTok.text);
                if (policy.length > 32) throw error("BLS value: currency symbol exceeds 32 bytes");
                String policyHex = java.util.HexFormat.of().formatHex(policy);
                var inner = assets.computeIfAbsent(policyHex, k -> new java.util.TreeMap<>());
                expect(TokenType.LBRACKET);
                while (!current.is(TokenType.RBRACKET) && !current.is(TokenType.EOF)) {
                    expect(TokenType.LPAREN);
                    Token tokTok = current;
                    expect(TokenType.BYTESTRING_LITERAL);
                    byte[] token = hexToBytes(tokTok.text);
                    if (token.length > 32) throw error("value: token name exceeds 32 bytes");
                    String tokenHex = java.util.HexFormat.of().formatHex(token);
                    Token qtyTok = current;
                    expect(TokenType.INTEGER_LITERAL);
                    BigInteger qty = new BigInteger(qtyTok.text);
                    if (qty.compareTo(qMax) > 0 || qty.compareTo(qMin) < 0)
                        throw error("value: quantity out of range [-2^127, 2^127-1]");
                    expect(TokenType.RPAREN);
                    BigInteger sum = inner.getOrDefault(tokenHex, BigInteger.ZERO).add(qty); // merge duplicates
                    if (sum.compareTo(qMax) > 0 || sum.compareTo(qMin) < 0)
                        throw error("value: merged quantity out of range [-2^127, 2^127-1]");
                    inner.put(tokenHex, sum);
                }
                expect(TokenType.RBRACKET);
                expect(TokenType.RPAREN);
            }
            expect(TokenType.RBRACKET);
            // Canonicalize: drop zero quantities and then empty inner maps.
            var canon =
                new java.util.TreeMap<String, java.util.SortedMap<String, BigInteger>>();
            for (var pe : assets.entrySet()) {
                var ci = new java.util.TreeMap<String, BigInteger>();
                for (var te : pe.getValue().entrySet())
                    if (te.getValue().signum() != 0) ci.put(te.getKey(), te.getValue());
                if (!ci.isEmpty()) canon.put(pe.getKey(), ci);
            }
            return new UplcAst.Const.ValueValue(canon);
        }

        private UplcAst.Const parseListLiteral() {
            expect(TokenType.LBRACKET);
            if (accept(TokenType.RBRACKET)) {
                return new UplcAst.Const.ProtoList(List.of());
            }
            List<UplcAst.Const> elements = new ArrayList<>();
            while (!current.is(TokenType.RBRACKET) && !current.is(TokenType.EOF)) {
                elements.add(parseConstLiteral());
            }
            expect(TokenType.RBRACKET);
            return new UplcAst.Const.ProtoList(elements);
        }

        /** Parse a compound literal — a pair: (value1 value2) or just a single value in parens. */
        private UplcAst.Const parseCompoundLiteral() {
            expect(TokenType.LPAREN);
            UplcAst.Const first = parseConstLiteral();
            if (accept(TokenType.RPAREN)) {
                return first;
            }
            // In conformance format, pairs use space: (val1 val2), not comma
            UplcAst.Const second = parseConstLiteral();
            expect(TokenType.RPAREN);
            return new UplcAst.Const.ProtoPair(first, second);
        }

        /** Parse a single constant literal value. */
        private UplcAst.Const parseConstLiteral() {
            return switch (current.type) {
                case INTEGER_LITERAL -> {
                    Token lit = current;
                    advance();
                    yield new UplcAst.Const.IntegerValue(new BigInteger(lit.text));
                }
                case BOOL_LITERAL -> {
                    Token lit = current;
                    advance();
                    yield new UplcAst.Const.BoolValue("True".equals(lit.text));
                }
                case STRING_LITERAL -> {
                    Token lit = current;
                    advance();
                    yield new UplcAst.Const.StringValue(lit.text);
                }
                case BYTESTRING_LITERAL -> {
                    Token lit = current;
                    advance();
                    yield new UplcAst.Const.ByteStringValue(hexToBytes(lit.text));
                }
                case UNIT_LITERAL -> {
                    advance();
                    yield new UplcAst.Const.UnitValue();
                }
                case NAME -> {
                    String text = current.text;
                    if (text.equals("I") || text.equals("B") || text.equals("Constr")
                        || text.equals("List") || text.equals("Map")) {
                        yield parseBareDataConstructor();
                    }
                    throw error("expected constant literal but got " + current.type);
                }
                case LPAREN -> {
                    yield parseCompoundLiteral();
                }
                case LBRACKET -> {
                    yield parseListLiteral();
                }
                default -> throw error("expected constant literal but got " + current.type);
            };
        }

        /** Parse a data value: either hex bytes #hex or a constructor form (I n), (B #hex),
         *  (Constr tag [fields...]), (Map [(k,v)...]), (List [...]).
         *  Called from parseConstant when type is "data".
         *  Does NOT consume the outer RPAREN — caller does that. */
        private UplcAst.Const parseDataValue() {
            // Hex format: (con data #hex)
            if (current.is(TokenType.BYTESTRING_LITERAL)) {
                Token lit = current;
                advance();
                return new UplcAst.Const.DataValue(hexToBytes(lit.text));
            }
            // Constructor format: (con data (Constr ...)) etc.
            expect(TokenType.LPAREN);
            // Current is the data constructor name
            if (!current.is(TokenType.NAME)) {
                throw error("expected data constructor name but got " + current.type);
            }
            String dataCtor = current.text;
            advance(); // consume constructor name

            return switch (dataCtor) {
                case "I" -> {
                    Token lit = current;
                    expect(TokenType.INTEGER_LITERAL);
                    expect(TokenType.RPAREN);
                    byte[] cbor = Builtins.encodeCborInteger(new BigInteger(lit.text));
                    yield new UplcAst.Const.DataValue(cbor);
                }
                case "B" -> {
                    Token lit = current;
                    expect(TokenType.BYTESTRING_LITERAL);
                    expect(TokenType.RPAREN);
                    byte[] cbor = Builtins.encodeCborByteString(hexToBytes(lit.text));
                    yield new UplcAst.Const.DataValue(cbor);
                }
                case "Constr" -> {
                    Token tagTok = current;
                    expect(TokenType.INTEGER_LITERAL);
                    BigInteger tag = new BigInteger(tagTok.text);
                    // Parse the fields list: [field1 field2 ...]
                    expect(TokenType.LBRACKET);
                    List<UplcAst.Const> fields = new ArrayList<>();
                    while (!current.is(TokenType.RBRACKET) && !current.is(TokenType.EOF)) {
                        if (current.is(TokenType.LPAREN)) {
                            fields.add(parseDataConstructor());
                        } else if (current.is(TokenType.NAME)) {
                            fields.add(parseBareDataConstructor());
                        } else {
                            throw error("expected data element or ']', got " + current.type);
                        }
                    }
                    expect(TokenType.RBRACKET);
                    expect(TokenType.RPAREN);
                    var protoList = new UplcAst.Const.ProtoList(fields);
                    byte[] cbor = Builtins.encodeCborConstr(tag, protoList);
                    yield new UplcAst.Const.DataValue(cbor);
                }
                case "Map" -> {
                    // (Map [(k1, v1), (k2, v2), ...]) — comma-separated pairs
                    expect(TokenType.LBRACKET);
                    List<UplcAst.Const.ProtoPair> pairs = new ArrayList<>();
                    while (!current.is(TokenType.RBRACKET) && !current.is(TokenType.EOF)) {
                        expect(TokenType.LPAREN);
                        UplcAst.Const key = parseMapEntryValue();
                        UplcAst.Const val = parseMapEntryValue();
                        expect(TokenType.RPAREN);
                        if (!(key instanceof UplcAst.Const.DataValue dvKey)) {
                            throw error("Map key must be DataValue");
                        }
                        if (!(val instanceof UplcAst.Const.DataValue dvVal)) {
                            throw error("Map value must be DataValue");
                        }
                        pairs.add(new UplcAst.Const.ProtoPair(dvKey, dvVal));
                    }
                    expect(TokenType.RBRACKET);
                    expect(TokenType.RPAREN);
                    byte[] cbor = Builtins.encodeCborMap(pairs);
                    yield new UplcAst.Const.DataValue(cbor);
                }
                case "List" -> {
                    // (List [I 0, I 1, ...]) — elements may be bare data constructors
                    expect(TokenType.LBRACKET);
                    List<UplcAst.Const> elems = new ArrayList<>();
                    while (!current.is(TokenType.RBRACKET) && !current.is(TokenType.EOF)) {
                        if (current.is(TokenType.LPAREN)) {
                            // Parenthesized element: (I 0)
                            elems.add(parseDataConstructor());
                        } else if (current.is(TokenType.NAME)) {
                            // Bare data constructor: I 0
                            elems.add(parseBareDataConstructor());
                        } else {
                            throw error("expected data element or ']', got " + current.type);
                        }
                    }
                    expect(TokenType.RBRACKET);
                    expect(TokenType.RPAREN);
                    var protoList = new UplcAst.Const.ProtoList(elems);
                    byte[] cbor = Builtins.encodeCborList(protoList);
                    yield new UplcAst.Const.DataValue(cbor);
                }
                default -> throw error("unknown data constructor: " + dataCtor);
            };
        }

        /** Parse a data constructor term like (I 42) or (B #01). Consumes LPAREN, the ctor,
         *  its argument, and RPAREN. Returns the DataValue. */
        private UplcAst.Const.DataValue parseBareDataConstructor() {
            return parseMapEntryValue();
        }

        /** Parse a map entry value: supports I, B, Constr, Map, List as constructors within a map pair.
         *  These are bare (not wrapped in extra parens), e.g., `I 12345` or `List [I -123]`. */
        private UplcAst.Const.DataValue parseMapEntryValue() {
            if (!current.is(TokenType.NAME)) {
                throw error("expected data constructor in map entry, got " + current.type);
            }
            String dataCtor = current.text;
            advance();

            return switch (dataCtor) {
                case "I" -> {
                    Token lit = current;
                    expect(TokenType.INTEGER_LITERAL);
                    byte[] cbor = Builtins.encodeCborInteger(new BigInteger(lit.text));
                    yield new UplcAst.Const.DataValue(cbor);
                }
                case "B" -> {
                    Token lit = current;
                    expect(TokenType.BYTESTRING_LITERAL);
                    byte[] cbor = Builtins.encodeCborByteString(hexToBytes(lit.text));
                    yield new UplcAst.Const.DataValue(cbor);
                }
                case "Constr" -> {
                    Token tagTok = current;
                    expect(TokenType.INTEGER_LITERAL);
                    BigInteger tag = new BigInteger(tagTok.text);
                    expect(TokenType.LBRACKET);
                    List<UplcAst.Const> fields = new ArrayList<>();
                    while (!current.is(TokenType.RBRACKET) && !current.is(TokenType.EOF)) {
                        if (current.is(TokenType.NAME)) {
                            fields.add(parseMapEntryValue());
                        } else if (current.is(TokenType.LPAREN)) {
                            advance();
                            fields.add(parseMapEntryValue());
                            expect(TokenType.RPAREN);
                        } else {
                            throw error("expected data element in Constr, got " + current.type);
                        }
                    }
                    expect(TokenType.RBRACKET);
                    var protoList = new UplcAst.Const.ProtoList(fields);
                    byte[] cbor = Builtins.encodeCborConstr(tag, protoList);
                    yield new UplcAst.Const.DataValue(cbor);
                }
                case "List" -> {
                    expect(TokenType.LBRACKET);
                    List<UplcAst.Const> elems = new ArrayList<>();
                    while (!current.is(TokenType.RBRACKET) && !current.is(TokenType.EOF)) {
                        if (current.is(TokenType.NAME)) {
                            elems.add(parseMapEntryValue());
                        } else if (current.is(TokenType.LPAREN)) {
                            advance();
                            elems.add(parseMapEntryValue());
                            expect(TokenType.RPAREN);
                        } else {
                            throw error("expected data element in List, got " + current.type);
                        }
                    }
                    expect(TokenType.RBRACKET);
                    var protoList = new UplcAst.Const.ProtoList(elems);
                    byte[] cbor = Builtins.encodeCborList(protoList);
                    yield new UplcAst.Const.DataValue(cbor);
                }
                case "Map" -> {
                    // Nested Map in a map entry
                    expect(TokenType.LBRACKET);
                    List<UplcAst.Const.ProtoPair> pairs = new ArrayList<>();
                    while (!current.is(TokenType.RBRACKET) && !current.is(TokenType.EOF)) {
                        expect(TokenType.LPAREN);
                        UplcAst.Const key = parseMapEntryValue();
                        UplcAst.Const val = parseMapEntryValue();
                        expect(TokenType.RPAREN);
                        if (!(key instanceof UplcAst.Const.DataValue dvKey)) throw error("Map key must be DataValue");
                        if (!(val instanceof UplcAst.Const.DataValue dvVal)) throw error("Map value must be DataValue");
                        pairs.add(new UplcAst.Const.ProtoPair(dvKey, dvVal));
                    }
                    expect(TokenType.RBRACKET);
                    byte[] cbor = Builtins.encodeCborMap(pairs);
                    yield new UplcAst.Const.DataValue(cbor);
                }
                default -> throw error("unknown data constructor in map entry: " + dataCtor);
            };
        }

        private UplcAst.Const.DataValue parseDataConstructor() {
            if (!current.is(TokenType.NAME)) {
                throw error("expected data constructor name (I, B, Constr, Map, List) but got " + current.type);
            }
            String dataCtor = current.text;
            advance(); // consume constructor name

            return switch (dataCtor) {
                case "I" -> {
                    Token lit = current;
                    expect(TokenType.INTEGER_LITERAL);
                    expect(TokenType.RPAREN);
                    byte[] cbor = Builtins.encodeCborInteger(new BigInteger(lit.text));
                    yield new UplcAst.Const.DataValue(cbor);
                }
                case "B" -> {
                    Token lit = current;
                    expect(TokenType.BYTESTRING_LITERAL);
                    expect(TokenType.RPAREN);
                    byte[] cbor = Builtins.encodeCborByteString(hexToBytes(lit.text));
                    yield new UplcAst.Const.DataValue(cbor);
                }
                case "Constr" -> {
                    Token tagTok = current;
                    expect(TokenType.INTEGER_LITERAL);
                    BigInteger tag = new BigInteger(tagTok.text);
                    expect(TokenType.LBRACKET);
                    List<UplcAst.Const> fields = new ArrayList<>();
                    while (!current.is(TokenType.RBRACKET) && !current.is(TokenType.EOF)) {
                        expect(TokenType.LPAREN);
                        fields.add(parseDataConstructor());
                    }
                    expect(TokenType.RBRACKET);
                    expect(TokenType.RPAREN);
                    var protoList = new UplcAst.Const.ProtoList(fields);
                    byte[] cbor = Builtins.encodeCborConstr(tag, protoList);
                    yield new UplcAst.Const.DataValue(cbor);
                }
                default -> throw error("expected simple data constructor (I, B) but got " + dataCtor);
            };
        }

        private UplcAst.Term parseBuiltin() {
            expect(TokenType.BUILTIN);
            Token nameTok = current;
            expect(TokenType.NAME);
            Integer index = BUILTIN_INDEX.get(nameTok.text);
            if (index == null) {
                throw error("unknown builtin: " + nameTok.text);
            }
            expect(TokenType.RPAREN);
            return new UplcAst.Term.Builtin(index);
        }

        private UplcAst.Term parseDelay() {
            expect(TokenType.DELAY);
            UplcAst.Term term = parseTerm();
            expect(TokenType.RPAREN);
            return new UplcAst.Term.Delay(term);
        }

        private UplcAst.Term parseForce() {
            expect(TokenType.FORCE);
            UplcAst.Term term = parseTerm();
            expect(TokenType.RPAREN);
            return new UplcAst.Term.Force(term);
        }

        private UplcAst.Term parseError() {
            expect(TokenType.ERROR);
            expect(TokenType.RPAREN);
            return new UplcAst.Term.Error();
        }

        private UplcAst.Term parseConstr() {
            // constr requires version >= 1.1.0
            if (programVersion == null || programVersion.major() < 1 ||
                (programVersion.major() == 1 && programVersion.minor() == 0)) {
                throw error("constr requires UPLC version >= 1.1.0, got " + programVersion);
            }
            expect(TokenType.CONSTR);
            Token tagTok = current;
            expect(TokenType.INTEGER_LITERAL);
            java.math.BigInteger tag;
            try {
                tag = new java.math.BigInteger(tagTok.text);
            } catch (NumberFormatException e) {
                throw error("invalid constructor tag: " + tagTok.text);
            }
            if (tag.signum() < 0) throw error("constructor tag must be non-negative");
            // Constructor tags are Word64; a tag >= 2^64 is a parse error.
            if (tag.bitLength() > 64) throw error("constructor tag exceeds 2^64-1: " + tag);
            List<UplcAst.Term> fields = new ArrayList<>();
            while (!accept(TokenType.RPAREN)) {
                fields.add(parseTerm());
            }
            return new UplcAst.Term.Constr(tag, List.copyOf(fields));
        }

        private UplcAst.Term parseCase() {
            expect(TokenType.CASE);
            UplcAst.Term scrutinee = parseTerm();
            List<UplcAst.Term.Branch> branches = new ArrayList<>();
            int positionalTag = 0;
            while (!accept(TokenType.RPAREN)) {
                if (current.type == TokenType.LPAREN) {
                    // Peek ahead: if next token is an integer followed by a name, it's an explicit-tag branch
                    // Otherwise, it's a positional branch — let parseTerm handle the LPAREN
                    if (isExplicitTagBranch()) {
                        expect(TokenType.LPAREN);
                        long constrTag = Long.parseLong(current.text);
                        advance();
                        List<UplcAst.Name> bindings = new ArrayList<>();
                        while (current.type == TokenType.NAME
                            && !current.text.isEmpty()
                            && Character.isLowerCase(current.text.charAt(0))) {
                            bindings.add(new UplcAst.Name(current.text, -1));
                            advance();
                        }
                        UplcAst.Term body = parseTerm();
                        expect(TokenType.RPAREN);
                        branches.add(new UplcAst.Term.Branch(constrTag, bindings, body));
                    } else {
                        // Positional branch: let parseTerm consume the LPAREN and parse the full term
                        UplcAst.Term body = parseTerm();
                        branches.add(new UplcAst.Term.Branch(positionalTag++, List.of(), body));
                    }
                } else {
                    // Bare positional branch (no parens)
                    UplcAst.Term body = parseTerm();
                    branches.add(new UplcAst.Term.Branch(positionalTag++, List.of(), body));
                }
            }
            return new UplcAst.Term.Case(scrutinee, branches);
        }

        /** Peek ahead to check if we're at the start of an explicit-tag branch like {@code (0 x ...)}. */
        private boolean isExplicitTagBranch() {
            int savedPos = pos;
            int savedLine = line;
            int savedCol = col;
            Token savedTok = current;
            // Expect LPAREN is current, consume it
            if (!accept(TokenType.LPAREN)) return false;
            // Check for integer tag
            if (!(current.type == TokenType.NAME && isIntegerString(current.text))) {
                // Restore and return false
                restoreState(savedPos, savedLine, savedCol, savedTok);
                return false;
            }
            advance(); // consume tag
            // Check for at least one binding name
            boolean hasBinding = current.type == TokenType.NAME
                && !current.text.isEmpty()
                && Character.isLowerCase(current.text.charAt(0));
            // Restore state
            restoreState(savedPos, savedLine, savedCol, savedTok);
            return hasBinding;
        }

        private void restoreState(int pos, int line, int col, Token tok) {
            this.pos = pos;
            this.line = line;
            this.col = col;
            this.current = tok;
        }

        /** Returns true if s is a valid integer string (decimal). */
        private static boolean isIntegerString(String s) {
            if (s == null || s.isEmpty()) return false;
            int start = s.charAt(0) == '-' ? 1 : 0;
            if (start >= s.length()) return false;
            for (int i = start; i < s.length(); i++) {
                if (!Character.isDigit(s.charAt(i))) return false;
            }
            return true;
        }

        private UplcAst.Term parseApplication() {
            expect(TokenType.LBRACKET);
            UplcAst.Term result = parseTerm();
            while (!accept(TokenType.RBRACKET)) {
                UplcAst.Term arg = parseTerm();
                result = new UplcAst.Term.Apply(result, arg);
            }
            return result;
        }

        private UplcAst.Term parseVariable() {
            Token tok = current;
            advance(); // consume it
            // Try to parse as de Bruijn index
            try {
                int index = Integer.parseInt(tok.text);
                return new UplcAst.Term.Variable(UplcAst.Name.deBruijn(index));
            } catch (NumberFormatException e) {
                return new UplcAst.Term.Variable(UplcAst.Name.text(tok.text));
            }
        }
    }

    // --- De Bruijn conversion -------------------------------------------------

    /** Convert a program with textual names to de Bruijn indices. */
    public static UplcAst.Program toDeBruijn(UplcAst.Program program) {
        return new UplcAst.Program(
            program.version(),
            toDeBruijn(program.term(), java.util.List.of()));
    }

    private static UplcAst.Term toDeBruijn(UplcAst.Term term, java.util.List<String> env) {
        return switch (term) {
            case UplcAst.Term.Variable(var name) -> {
                if (name.isDeBruijn()) yield term;
                int idx = env.indexOf(name.text());
                if (idx < 0) throw new IllegalArgumentException(
                    "Unbound variable: " + name.text());
                // Plutus/Cardano use 1-based de Bruijn indices (innermost binder
                // is 1); env.indexOf is 0-based, so add one.
                yield new UplcAst.Term.Variable(UplcAst.Name.deBruijn(idx + 1));
            }
            case UplcAst.Term.Lambda(var name, var body) -> {
                var newEnv = new java.util.ArrayList<>(env);
                newEnv.addFirst(name.text());
                yield new UplcAst.Term.Lambda(name, toDeBruijn(body, newEnv));
            }
            case UplcAst.Term.Apply(var fn, var arg) ->
                new UplcAst.Term.Apply(toDeBruijn(fn, env), toDeBruijn(arg, env));
            case UplcAst.Term.Delay(var body) ->
                new UplcAst.Term.Delay(toDeBruijn(body, env));
            case UplcAst.Term.Force(var body) ->
                new UplcAst.Term.Force(toDeBruijn(body, env));
            case UplcAst.Term.Constr(java.math.BigInteger tag, var fields) ->
                new UplcAst.Term.Constr(tag, fields.stream()
                    .map(f -> toDeBruijn(f, env)).toList());
            case UplcAst.Term.Case(var scrutinee, var branches) -> {
                var newScrutinee = toDeBruijn(scrutinee, env);
                var newBranches = branches.stream().map(b -> {
                    var branchEnv = new java.util.ArrayList<>(env);
                    for (var binding : b.bindings()) {
                        branchEnv.addFirst(binding.text());
                    }
                    var newBody = toDeBruijn(b.body(), branchEnv);
                    return new UplcAst.Term.Branch(b.constrTag(), b.bindings(), newBody);
                }).toList();
                yield new UplcAst.Term.Case(newScrutinee, newBranches);
            }
            default -> term;
        };
    }
}
