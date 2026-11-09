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
 *
 * <pre>{@code
 * program    = "(" "program" version term ")"
 * term       = "(" ( "lam" name term
 *                  | "con" type-name literal
 *                  | "builtin" name
 *                  | "delay" term
 *                  | "force" term
 *                  | "error" ")"
 *                  | "constr" integer term* ")"
 *                  | "case" term term* ")" )
 *            | "[" term+ "]"
 *            | name
 *            | integer-literal        (de Bruijn index)
 * version    = integer "." integer "." integer
 * type-name  = "integer" | "bytestring" | "string" | "bool" | "unit"
 *            | "data" | "list" | "pair"
 *            | "bls12_381_G1_element" | "bls12_381_G2_element"
 *            | "bls12_381_MlResult"
 * literal    = integer | "#" hex | "\"" chars "\"" | "True" | "False" | "()"
 * name       = alpha (alpha | digit | "_" | "'" | "-")*
 * }</pre>
 *
 * <p>Application {@code [f x y]} is left-associative: {@code Apply(Apply(f, x), y)}. C-style {@code
 * --} line comments are skipped.
 */
public final class UplcParser {

  private UplcParser() {}

  // ---- Token types ---------------------------------------------------------
  private enum TokenType {
    LPAREN,
    RPAREN,
    LBRACKET,
    RBRACKET,
    PROGRAM,
    LAM,
    CON,
    BUILTIN,
    DELAY,
    FORCE,
    ERROR,
    CONSTR,
    CASE,
    INTEGER_LITERAL,
    BYTESTRING_LITERAL,
    STRING_LITERAL,
    BOOL_LITERAL,
    UNIT_LITERAL,
    VERSION,
    NAME,
    EOF
  }

  private record Token(TokenType type, String text, int position) {
    boolean is(TokenType t) {
      return type == t;
    }
  }

  // ---- Builtin name → index map --------------------------------------------
  private static final Map<String, Integer> BUILTIN_INDEX = new HashMap<>();

  static {
    for (UplcAst.BuiltinFunction b : UplcAst.BuiltinFunction.values()) {
      BUILTIN_INDEX.put(builtinName(b), b.index());
    }
  }

  /**
   * The canonical UPLC textual name of a builtin (e.g. {@code addInteger}, {@code
   * bls12_381_G1_add}) — matches the cost-model JSON keys.
   */
  static String builtinName(UplcAst.BuiltinFunction b) {
    return BuiltinNames.of(b);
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
    return parse(text, false);
  }

  /**
   * As {@link #parse(String)}, as the textual parser of the plutus release {@code rules} reads a
   * program. They differ from it in one place: plutus 1.68.0.0 ({@code 0768946c}) and 1.71.0.0
   * ({@code 261766ad}) refuse a {@code value} literal that is not in canonical form — currency
   * symbols, and the token names of each currency, strictly ascending; no empty token list; no zero
   * quantity ({@code plutus-core/plutus-core/src/PlutusCore/Parser/Builtin.hs:172-179}, {@code
   * conValue = parseNestedList >>= Value.buildValueWith …}, at both releases) — where {@link
   * #parse(String)} keeps the canonicalising reading of plutus {@code 252301cb} (and 1.63.0.0),
   * {@code Value.fromList} ({@code Builtin.hs:93-100}), which the vendored {@code 252301cb}
   * conformance corpus pins. The textual parser is tooling: no script reaches the ledger as text.
   *
   * @param rules the plutus release whose textual parser to follow
   */
  public static UplcAst.Program parse(String text, PlutusRules rules) {
    java.util.Objects.requireNonNull(rules, "rules");
    return parse(text, true);
  }

  private static UplcAst.Program parse(String text, boolean canonicalValueLiterals) {
    var parser = new State(text, canonicalValueLiterals);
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

    /** Refuse a non-canonical {@code value} literal instead of canonicalising it. */
    private final boolean canonicalValueLiterals;

    State(String input, boolean canonicalValueLiterals) {
      this.input = input;
      this.canonicalValueLiterals = canonicalValueLiterals;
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
          pos++;
          col++;
          if (pos < input.length() && input.charAt(pos) == ')') {
            pos++;
            col++;
            current = new Token(TokenType.UNIT_LITERAL, "()", start);
          } else {
            current = new Token(TokenType.LPAREN, "(", start);
          }
        }
        case ')' -> {
          pos++;
          col++;
          current = new Token(TokenType.RPAREN, ")", start);
        }
        case '[' -> {
          pos++;
          col++;
          current = new Token(TokenType.LBRACKET, "[", start);
        }
        case ']' -> {
          pos++;
          col++;
          current = new Token(TokenType.RBRACKET, "]", start);
        }

        case '"' -> {
          pos++;
          col++;
          int stringStart = pos;
          while (pos < input.length() && input.charAt(pos) != '"') {
            char ch = input.charAt(pos);
            if (ch == '\\' && pos + 1 < input.length()) pos++;
            pos++;
            col++;
          }
          if (pos >= input.length()) throw error("unterminated string literal");
          String str = unescape(input.substring(stringStart, pos));
          pos++;
          col++; // closing quote
          current = new Token(TokenType.STRING_LITERAL, str, start);
        }

        case '#' -> {
          pos++;
          col++;
          int hexStart = pos;
          while (pos < input.length() && isHexDigit(input.charAt(pos))) {
            pos++;
            col++;
          }
          String hex = input.substring(hexStart, pos);
          if (!hex.isEmpty() && hex.length() % 2 != 0)
            throw error("hex literal must have even number of digits: " + hex);
          current = new Token(TokenType.BYTESTRING_LITERAL, hex, start);
        }

        case '0' -> {
          if (pos + 1 < input.length() && input.charAt(pos + 1) == 'x') {
            pos += 2;
            col += 2;
            int hexStart = pos;
            while (pos < input.length() && isHexDigit(input.charAt(pos))) {
              pos++;
              col++;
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
          if (isDigit(c)
              || ((c == '-' || c == '+')
                  && pos + 1 < input.length()
                  && isDigit(input.charAt(pos + 1)))) {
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
          if (c == '\n') {
            line++;
            col = 1;
          } else col++;
          pos++;
        } else if (c == '-' && pos + 1 < input.length() && input.charAt(pos + 1) == '-') {
          pos += 2;
          col += 2;
          while (pos < input.length() && input.charAt(pos) != '\n') {
            pos++;
            col++;
          }
        } else {
          break;
        }
      }
    }

    private void readNumberOrVersion(int start) {
      if (pos < input.length() && (input.charAt(pos) == '-' || input.charAt(pos) == '+')) {
        pos++;
        col++;
      }
      while (pos < input.length() && isDigit(input.charAt(pos))) {
        pos++;
        col++;
      }
      // Try version: digits.digits.digits
      int savedPos = pos, savedLine = line, savedCol = col;
      if (pos < input.length() && input.charAt(pos) == '.') {
        pos++;
        col++;
        if (pos < input.length() && isDigit(input.charAt(pos))) {
          while (pos < input.length() && isDigit(input.charAt(pos))) {
            pos++;
            col++;
          }
          if (pos < input.length() && input.charAt(pos) == '.') {
            pos++;
            col++;
            if (pos < input.length() && isDigit(input.charAt(pos))) {
              while (pos < input.length() && isDigit(input.charAt(pos))) {
                pos++;
                col++;
              }
              current = new Token(TokenType.VERSION, input.substring(start, pos), start);
              return;
            }
          }
        }
        // Not a version, backtrack
        pos = savedPos;
        line = savedLine;
        col = savedCol;
      }
      current = new Token(TokenType.INTEGER_LITERAL, input.substring(start, pos), start);
    }

    private void readNameOrKeyword(int start) {
      // Read full name: alpha (alpha|digit|_|'|-)*
      // The first character is already confirmed (or we start with '-')
      if (pos < input.length() && input.charAt(pos) == '-') {
        pos++;
        col++;
      }
      while (pos < input.length() && isNameChar(input.charAt(pos))) {
        pos++;
        col++;
      }
      String text = input.substring(start, pos);
      TokenType type = keywordType(text);
      current = new Token(type, text, start);
    }

    private static TokenType keywordType(String text) {
      return switch (text) {
        case "program" -> TokenType.PROGRAM;
        case "lam" -> TokenType.LAM;
        case "con" -> TokenType.CON;
        case "builtin" -> TokenType.BUILTIN;
        case "delay" -> TokenType.DELAY;
        case "force" -> TokenType.FORCE;
        case "error" -> TokenType.ERROR;
        case "constr" -> TokenType.CONSTR;
        case "case" -> TokenType.CASE;
        case "True" -> TokenType.BOOL_LITERAL;
        case "False" -> TokenType.BOOL_LITERAL;
        default -> TokenType.NAME;
      };
    }

    // ---- Char classification ----------------------------------------------

    private static boolean isDigit(char c) {
      return c >= '0' && c <= '9';
    }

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
      String[] n = {
        "NUL", "SOH", "STX", "ETX", "EOT", "ENQ", "ACK", null, null, null, null, null, null, null,
        "SO", "SI", "DLE", "DC1", "DC2", "DC3", "DC4", "NAK", "SYN", "ETB", "CAN", "EM", "SUB",
        "ESC", "FS", "GS", "RS", "US"
      };
      var m = new java.util.HashMap<String, Integer>();
      for (int i = 0; i < n.length; i++) if (n[i] != null) m.put(n[i], i);
      m.put("DEL", 0x7F);
      m.put("SP", 0x20);
      return m;
    }

    /**
     * Decode the Haskell-style escapes in a UPLC string literal: \\ \" \', the single-letter
     * controls \a \b \f \n \r \t \v, decimal (\NNN) / hex (\xHH..) / octal (\o..) numeric escapes
     * giving full Unicode codepoints, the named controls (\NUL..\US, \DEL, \SP), and the empty
     * separator \&.
     */
    // Instance (not static) so the numeric arms below can throw the positioned error(...)
    // the parser contract promises.
    private String unescape(String s) {
      if (!s.contains("\\")) return s;
      var sb = new StringBuilder(s.length());
      for (int i = 0; i < s.length(); i++) {
        char c = s.charAt(i);
        if (c != '\\' || i + 1 >= s.length()) {
          sb.append(c);
          continue;
        }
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
          case '&' -> {
            /* empty separator — produces nothing */
          }
          case '0', '1', '2', '3', '4', '5', '6', '7', '8', '9' -> {
            int start = i;
            while (i < s.length() && isDigit(s.charAt(i))) i++;
            try {
              sb.appendCodePoint(Integer.parseInt(s.substring(start, i)));
            } catch (IllegalArgumentException e) {
              throw error("Invalid escape sequence: " + e.getMessage());
            }
            i--;
          }
          case 'x' -> {
            int start = i + 1, j = start;
            while (j < s.length() && isHexDigit(s.charAt(j))) j++;
            if (j > start) {
              try {
                sb.appendCodePoint(Integer.parseInt(s.substring(start, j), 16));
              } catch (IllegalArgumentException e) {
                throw error("Invalid escape sequence: " + e.getMessage());
              }
              i = j - 1;
            } else sb.append(esc);
          }
          case 'o' -> {
            int start = i + 1, j = start;
            while (j < s.length() && isOctDigit(s.charAt(j))) j++;
            if (j > start) {
              try {
                sb.appendCodePoint(Integer.parseInt(s.substring(start, j), 8));
              } catch (IllegalArgumentException e) {
                throw error("Invalid escape sequence: " + e.getMessage());
              }
              i = j - 1;
            } else sb.append(esc);
          }
          default -> {
            // Multi-letter named control escape (maximal munch: 3 then 2 chars).
            Integer cp = null;
            int len = 0;
            for (int l = 3; l >= 2; l--) {
              if (i + l <= s.length()) {
                Integer v = NAMED_ESCAPES.get(s.substring(i, i + l));
                if (v != null) {
                  cp = v;
                  len = l;
                  break;
                }
              }
            }
            if (cp != null) {
              sb.appendCodePoint(cp);
              i += len - 1;
            } else sb.append(esc);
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
        bytes[i / 2] =
            (byte)
                ((Character.digit(hex.charAt(i), 16) << 4)
                    + Character.digit(hex.charAt(i + 1), 16));
      }
      return bytes;
    }

    // ---- Error reporting --------------------------------------------------

    private IllegalArgumentException error(String msg) {
      return new IllegalArgumentException(
          String.format("at line %d, column %d (pos %d): %s", line, col, pos, msg));
    }

    // ---- Parser helpers ---------------------------------------------------

    void expect(TokenType type) {
      if (current.type != type) {
        throw error(
            "expected "
                + type
                + " but found "
                + current.type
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

    private UplcAst.Version parseVersion(String text) {
      String[] parts = text.split("\\.");
      if (parts.length != 3) {
        throw error("invalid version: " + text);
      }
      int[] numbers = new int[3];
      for (int i = 0; i < 3; i++) {
        if (parts[i].isEmpty() || parts[i].charAt(0) == '-') {
          throw error("invalid version: " + text);
        }
        try {
          numbers[i] = Integer.parseInt(parts[i]);
        } catch (NumberFormatException e) {
          throw error("invalid version: " + text + " (" + e.getMessage() + ")");
        }
        if (numbers[i] < 0) {
          throw error("invalid version: " + text);
        }
      }
      return new UplcAst.Version(numbers[0], numbers[1], numbers[2]);
    }

    UplcAst.Term parseTerm() {
      return switch (current.type) {
        case LPAREN -> parseParenTerm();
        case LBRACKET -> parseApplication();
        case NAME,
            BOOL_LITERAL,
            UNIT_LITERAL,
            INTEGER_LITERAL,
            BYTESTRING_LITERAL,
            STRING_LITERAL ->
            parseVariable();
        default -> throw error("unexpected token: " + current.type);
      };
    }

    private UplcAst.Term parseParenTerm() {
      expect(TokenType.LPAREN);
      return switch (current.type) {
        case LAM -> parseLambda();
        case CON -> parseConstant();
        case BUILTIN -> parseBuiltin();
        case DELAY -> parseDelay();
        case FORCE -> parseForce();
        case ERROR -> parseError();
        case CONSTR -> parseConstr();
        case CASE -> parseCase();
        case NAME -> {
          // Could be type-name used directly: (integer 42)
          if (isTypeKeyword(current.text)) {
            yield parseConstant();
          }
          throw error("unexpected name in parenthesized term: " + current.text);
        }
        default -> throw error("unexpected token in parenthesized term: " + current.type);
      };
    }

    private static boolean isTypeKeyword(String s) {
      return switch (s) {
        case "integer",
            "bytestring",
            "string",
            "bool",
            "unit",
            "data",
            "list",
            "pair",
            "bls12_381_G1_element",
            "bls12_381_G2_element",
            "bls12_381_MlResult" ->
            true;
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
      if (!current.is(TokenType.NAME)
          && !current.is(TokenType.INTEGER_LITERAL)
          && !current.is(TokenType.BOOL_LITERAL)
          && !current.is(TokenType.STRING_LITERAL)
          && !current.is(TokenType.BYTESTRING_LITERAL)
          && !current.is(TokenType.UNIT_LITERAL)) {
        throw error("expected type name but got " + current.type);
      }
      String typeName = typeTok.text;
      advance();

      UplcAst.Const value =
          switch (typeName) {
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
              if (input.charAt(lit.position) == '#')
                throw error("BLS12-381 G1 element: must use 0x prefix, not #");
              yield UplcBlsLiterals.g1Literal(hexToBytes(lit.text), this::error);
            }
            case "bls12_381_G2_element" -> {
              Token lit = current;
              expect(TokenType.BYTESTRING_LITERAL);
              if (input.charAt(lit.position) == '#')
                throw error("BLS12-381 G2 element: must use 0x prefix, not #");
              yield UplcBlsLiterals.g2Literal(hexToBytes(lit.text), this::error);
            }
            default -> throw error("unsupported constant type: " + typeName);
          };
      expect(TokenType.RPAREN);
      return new UplcAst.Term.Constant(value);
    }

    /**
     * Parse a compound type annotation like (array bool) or (pair integer (pair bool unit)).
     * Returns the element type as a simple string for display purposes.
     */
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

    /**
     * Parse a typed value when the type annotation was compound (parsed). Validates element types
     * against the compound type annotation.
     */
    private UplcAst.Term parseTypedValue(String compoundType) {
      UplcAst.Const value;
      // The annotation builder concatenates names without whitespace around parens, so a nested
      // annotation reads "list(pair bool unit)", not "list (pair bool unit)": match on the head
      // constructor, not on a trailing space, or nested element types skip validation entirely.
      String head = compoundType == null ? "" : headToken(compoundType);
      String rest = compoundType == null ? "" : compoundType.substring(head.length()).trim();
      if (current.is(TokenType.LBRACKET)) {
        value = parseListLiteral();
        // Validate (and, for BLS element types, convert) array/list elements
        if ("array".equals(head) && !rest.isEmpty()) {
          value = checkListElements(value, rest);
          // Array (CIP-138) is a distinct constant type from list.
          value = new UplcAst.Const.ProtoArray(((UplcAst.Const.ProtoList) value).elements());
        } else if ("list".equals(head) && !rest.isEmpty()) {
          value = checkListElements(value, rest);
        }
      } else if (current.is(TokenType.LPAREN)) {
        value = parseCompoundLiteral();
        // Validate pair element types
        if ("pair".equals(head) && !rest.isEmpty()) {
          checkPairElements(value, compoundType);
        }
      } else if (current.is(TokenType.INTEGER_LITERAL)) {
        Token lit = current;
        advance();
        value = new UplcAst.Const.IntegerValue(new BigInteger(lit.text));
      } else if (current.is(TokenType.BOOL_LITERAL)) {
        Token lit = current;
        advance();
        value = new UplcAst.Const.BoolValue("True".equals(lit.text));
      } else if (current.is(TokenType.STRING_LITERAL)) {
        Token lit = current;
        advance();
        value = new UplcAst.Const.StringValue(lit.text);
      } else if (current.is(TokenType.BYTESTRING_LITERAL)) {
        Token lit = current;
        advance();
        value = new UplcAst.Const.ByteStringValue(hexToBytes(lit.text));
      } else if (current.is(TokenType.UNIT_LITERAL)) {
        advance();
        value = new UplcAst.Const.UnitValue();
      } else {
        throw error("expected value but got " + current.type);
      }
      expect(TokenType.RPAREN);
      return new UplcAst.Term.Constant(ofType(value, constantType(compoundType)));
    }

    /**
     * The literal as a constant of its annotated type. The literal grammar reads every {@code [ …
     * ]} as a list without an element type, so the type has to come from the annotation: a list
     * takes its element type (an empty one too), a {@code [ … ]} under an array type is an array, a
     * bytestring under a BLS12-381 element type is that group element, and the parts of a compound
     * literal take the parts of the type. The flat decoder builds exactly these constants from the
     * type a script carries, and {@code mkCons} checks its head against a list's element type. A
     * {@code null} type (an annotation this parser does not know) or a literal of another shape
     * than its type is left as read.
     */
    private UplcAst.Const ofType(UplcAst.Const value, UplcAst.Type type) {
      return switch (type) {
        case UplcAst.Type.ListOf(var element) when value instanceof UplcAst.Const.ProtoList list ->
            new UplcAst.Const.ProtoList(element, ofType(list.elements(), element));
        case UplcAst.Type.ArrayOf(var element) when value instanceof UplcAst.Const.ProtoList list ->
            new UplcAst.Const.ProtoArray(element, ofType(list.elements(), element));
        case UplcAst.Type.ArrayOf(var element)
            when value instanceof UplcAst.Const.ProtoArray array ->
            new UplcAst.Const.ProtoArray(element, ofType(array.elements(), element));
        case UplcAst.Type.PairOf(var first, var second)
            when value instanceof UplcAst.Const.ProtoPair pair ->
            new UplcAst.Const.ProtoPair(ofType(pair.fst(), first), ofType(pair.snd(), second));
        case UplcAst.Type.Ground ground
            when ground == UplcAst.Type.BLS12_381_G1_ELEMENT
                && value instanceof UplcAst.Const.ByteStringValue bytes ->
            UplcBlsLiterals.g1Literal(bytes.bytes(), this::error);
        case UplcAst.Type.Ground ground
            when ground == UplcAst.Type.BLS12_381_G2_ELEMENT
                && value instanceof UplcAst.Const.ByteStringValue bytes ->
            UplcBlsLiterals.g2Literal(bytes.bytes(), this::error);
        case null, default -> value;
      };
    }

    private List<UplcAst.Const> ofType(List<UplcAst.Const> values, UplcAst.Type type) {
      List<UplcAst.Const> typed = new ArrayList<>(values.size());
      for (UplcAst.Const value : values) {
        typed.add(ofType(value, type));
      }
      return typed;
    }

    private static final java.util.regex.Pattern TYPE_TOKEN =
        java.util.regex.Pattern.compile("[()]|[^()\\s]+");

    /**
     * The type a compound annotation names, e.g. {@code list (pair data data)} (the text {@link
     * #parseCompoundTypeAnnotation} returns), or {@code null} if it is not a type this parser
     * knows.
     */
    private static UplcAst.Type constantType(String annotation) {
      var tokens = new java.util.ArrayDeque<String>();
      var matcher = TYPE_TOKEN.matcher(annotation == null ? "" : annotation);
      while (matcher.find()) {
        tokens.add(matcher.group());
      }
      UplcAst.Type type = appliedType(tokens);
      return tokens.isEmpty() ? type : null;
    }

    /** {@code list a}, {@code array a}, {@code pair a b}, or the name of a type. */
    private static UplcAst.Type appliedType(java.util.Deque<String> tokens) {
      String head = tokens.poll();
      if (head == null) {
        return null;
      }
      switch (head) {
        case "list" -> {
          UplcAst.Type element = typeArgument(tokens);
          return element == null ? null : new UplcAst.Type.ListOf(element);
        }
        case "array" -> {
          UplcAst.Type element = typeArgument(tokens);
          return element == null ? null : new UplcAst.Type.ArrayOf(element);
        }
        case "pair" -> {
          UplcAst.Type first = typeArgument(tokens);
          UplcAst.Type second = typeArgument(tokens);
          return first == null || second == null ? null : new UplcAst.Type.PairOf(first, second);
        }
        default -> {
          return namedType(head);
        }
      }
    }

    /** A type in argument position: a name, or an applied type in parentheses. */
    private static UplcAst.Type typeArgument(java.util.Deque<String> tokens) {
      String next = tokens.poll();
      if (next == null) {
        return null;
      }
      if (!next.equals("(")) {
        return namedType(next);
      }
      UplcAst.Type type = appliedType(tokens);
      return ")".equals(tokens.poll()) ? type : null;
    }

    private static UplcAst.Type namedType(String name) {
      return switch (name) {
        case "integer" -> UplcAst.Type.INTEGER;
        case "bytestring" -> UplcAst.Type.BYTESTRING;
        case "string" -> UplcAst.Type.STRING;
        case "unit" -> UplcAst.Type.UNIT;
        case "bool" -> UplcAst.Type.BOOL;
        case "data" -> UplcAst.Type.DATA;
        case "bls12_381_G1_element" -> UplcAst.Type.BLS12_381_G1_ELEMENT;
        case "bls12_381_G2_element" -> UplcAst.Type.BLS12_381_G2_ELEMENT;
        case "bls12_381_mlresult", "bls12_381_MlResult" -> UplcAst.Type.BLS12_381_ML_RESULT;
        case "value" -> UplcAst.Type.VALUE;
        default -> null;
      };
    }

    /**
     * Type-check a list literal's elements against the annotated element type, returning the list
     * with any element that the annotation types as a BLS group element converted from its
     * bytestring form to the tagged constant.
     *
     * <p>The lexer has no way to tell {@code 0x…} inside {@code [ … ]} from an ordinary bytestring
     * literal, so the annotation is the only place the element type is known. Doing the conversion
     * here is what lets {@code BuiltinBls} demand tagged constants (AR2-07) without breaking the
     * upstream conformance corpus's {@code (con (list bls12_381_G{1,2}_element) [0x…])} literals.
     */
    private UplcAst.Const checkListElements(UplcAst.Const value, String expectedType) {
      if (!(value instanceof UplcAst.Const.ProtoList list)) return value;
      boolean g1 = "bls12_381_G1_element".equals(expectedType);
      boolean g2 = "bls12_381_G2_element".equals(expectedType);
      List<UplcAst.Const> converted = g1 || g2 ? new ArrayList<>(list.elements().size()) : null;
      for (var elem : list.elements()) {
        if (converted != null) {
          if (elem instanceof UplcAst.Const.ByteStringValue bs) {
            converted.add(
                g1
                    ? UplcBlsLiterals.g1Literal(bs.bytes(), this::error)
                    : UplcBlsLiterals.g2Literal(bs.bytes(), this::error));
            continue;
          }
          boolean alreadyTagged =
              g1
                  ? elem instanceof UplcAst.Const.Bls12_381_G1_Element
                  : elem instanceof UplcAst.Const.Bls12_381_G2_Element;
          if (!alreadyTagged)
            throw error(
                "expected element of type "
                    + expectedType
                    + " but got "
                    + elem.getClass().getSimpleName().replace("$", ""));
          converted.add(elem);
          continue;
        }
        checkElementAgainstType(elem, expectedType);
      }
      return converted == null ? value : new UplcAst.Const.ProtoList(converted);
    }

    /**
     * Check one constant against the type its annotation names: every ground type the constant
     * grammar knows (including the BLS element types, both {@code mlresult} spellings, and {@code
     * value}) plus the compound {@code pair}/{@code list}/{@code array} types, after stripping
     * balanced outer parentheses. A {@code pair} requires a {@link UplcAst.Const.ProtoPair} and
     * recurses via {@link #checkPairElements}; a {@code list} requires a {@link
     * UplcAst.Const.ProtoList} and recurses via {@link #checkListElements}; an {@code array}
     * accepts a {@link UplcAst.Const.ProtoList} or {@link UplcAst.Const.ProtoArray} and checks its
     * elements against the inner type. Anything else is rejected as an unknown type instead of
     * being silently assumed well-typed.
     */
    private void checkElementAgainstType(UplcAst.Const elem, String expectedType) {
      String type = stripOuterParens(expectedType == null ? "" : expectedType);
      switch (type) {
        case "bool" ->
            requireElementType(elem instanceof UplcAst.Const.BoolValue, elem, expectedType);
        case "integer" ->
            requireElementType(elem instanceof UplcAst.Const.IntegerValue, elem, expectedType);
        case "bytestring" ->
            requireElementType(elem instanceof UplcAst.Const.ByteStringValue, elem, expectedType);
        case "string" ->
            requireElementType(elem instanceof UplcAst.Const.StringValue, elem, expectedType);
        case "unit" ->
            requireElementType(elem instanceof UplcAst.Const.UnitValue, elem, expectedType);
        case "data" ->
            requireElementType(elem instanceof UplcAst.Const.DataValue, elem, expectedType);
        case "bls12_381_G1_element" ->
            requireElementType(
                elem instanceof UplcAst.Const.ByteStringValue
                    || elem instanceof UplcAst.Const.Bls12_381_G1_Element,
                elem,
                expectedType);
        case "bls12_381_G2_element" ->
            requireElementType(
                elem instanceof UplcAst.Const.ByteStringValue
                    || elem instanceof UplcAst.Const.Bls12_381_G2_Element,
                elem,
                expectedType);
        case "bls12_381_mlresult", "bls12_381_MlResult" ->
            requireElementType(
                elem instanceof UplcAst.Const.Bls12_381_MlResult, elem, expectedType);
        case "value" ->
            requireElementType(elem instanceof UplcAst.Const.ValueValue, elem, expectedType);
        default -> {
          // The annotation builder concatenates without whitespace around parens, so a nested
          // head reads "pair(..."/"list(..."/"array(..." with no separating space: match on the
          // head constructor, not on a trailing space.
          String innerHead = headToken(type);
          String innerRest = type.substring(innerHead.length()).trim();
          if (("pair".equals(innerHead) || "list".equals(innerHead) || "array".equals(innerHead))
              && innerRest.isEmpty()) {
            return; // degenerate head without a body: the old fall-through accepted it, keep that
          }
          if ("pair".equals(innerHead)) {
            requireElementType(elem instanceof UplcAst.Const.ProtoPair, elem, expectedType);
            checkPairElements(elem, type);
            return;
          }
          if ("list".equals(innerHead)) {
            requireElementType(elem instanceof UplcAst.Const.ProtoList, elem, expectedType);
            checkListElements(elem, innerRest);
            return;
          }
          if ("array".equals(innerHead)) {
            List<UplcAst.Const> nested;
            if (elem instanceof UplcAst.Const.ProtoList list) {
              nested = list.elements();
            } else if (elem instanceof UplcAst.Const.ProtoArray array) {
              nested = array.elements();
            } else {
              throw elementMismatch(elem, expectedType);
            }
            for (var nestedElem : nested) {
              checkElementAgainstType(nestedElem, innerRest);
            }
            return;
          }
          throw error("unknown type: " + expectedType);
        }
      }
    }

    private void requireElementType(boolean ok, UplcAst.Const elem, String expectedType) {
      if (!ok) {
        throw elementMismatch(elem, expectedType);
      }
    }

    private IllegalArgumentException elementMismatch(UplcAst.Const elem, String expectedType) {
      return error(
          "expected element of type "
              + expectedType
              + " but got "
              + elem.getClass().getSimpleName().replace("$", ""));
    }

    /**
     * The head constructor of a compound annotation: {@code list} of {@code list(pair bool unit)}.
     * Runs to the first space or parenthesis.
     */
    private static String headToken(String compoundType) {
      int i = 0;
      while (i < compoundType.length()) {
        char c = compoundType.charAt(i);
        if (c == ' ' || c == '(' || c == ')') {
          break;
        }
        i++;
      }
      return compoundType.substring(0, i);
    }

    /**
     * Strip balanced outer parentheses, e.g. {@code (pair bool unit)} to {@code pair bool unit}.
     */
    private static String stripOuterParens(String type) {
      String t = type.trim();
      while (t.startsWith("(") && t.endsWith(")")) {
        int depth = 0;
        boolean balanced = false;
        for (int i = 0; i < t.length(); i++) {
          char c = t.charAt(i);
          if (c == '(') {
            depth++;
          } else if (c == ')') {
            depth--;
            if (depth == 0) {
              balanced = i == t.length() - 1;
              break;
            }
          }
        }
        if (!balanced) {
          break;
        }
        t = t.substring(1, t.length() - 1).trim();
      }
      return t;
    }

    /** Check that pair elements match the expected pair type. */
    private void checkPairElements(UplcAst.Const value, String compoundType) {
      if (!(value instanceof UplcAst.Const.ProtoPair pair)) return;
      // The annotation builder concatenates without whitespace around parens, so this arrives as
      // "pair ...", "pair(...)", or "(pair ...)": drop one layer of parens and one "pair" head.
      String inner = stripOuterParens(compoundType);
      if ("pair".equals(headToken(inner))) {
        inner = inner.substring("pair".length()).trim();
      } else {
        inner = inner.trim();
      }
      if (inner.isEmpty()) {
        return; // degenerate head without components: the old fall-through accepted it, keep that
      }
      // Parse first type and remainder; the first type may itself be parenthesized.
      String firstType;
      String rest;
      if (inner.startsWith("(")) {
        int depth = 0;
        int end = -1;
        for (int i = 0; i < inner.length(); i++) {
          char c = inner.charAt(i);
          if (c == '(') {
            depth++;
          } else if (c == ')') {
            depth--;
            if (depth == 0) {
              end = i;
              break;
            }
          }
        }
        if (end < 0) {
          firstType = inner;
          rest = "";
        } else {
          firstType = inner.substring(0, end + 1).trim();
          rest = inner.substring(end + 1).trim();
        }
      } else if (inner.indexOf('(') >= 0) {
        int parenIdx = inner.indexOf('(');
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
      checkElementAgainstType(elem, expectedType);
    }

    /**
     * Parse a multi-asset Value literal (CIP-153): {@code [(#policy, [(#token, qty), ...]), ...]}.
     * Validated + canonicalized: currency/token keys must be &le; 32 bytes and quantities must lie
     * in [-2^127, 2^127-1] (else a parse error); duplicate keys are merged (quantities summed);
     * zero quantities and empty inner maps are dropped; keys are sorted (TreeMap). With {@link
     * #canonicalValueLiterals} (plutus 1.68 and 1.71, {@code Value.buildValueWith}, {@code
     * plutus-core/plutus-core/src/PlutusCore/Value.hs:692-757} at 1.71) a literal that would need
     * any of that is refused instead: currency symbols, and each currency's token names, must be
     * strictly ascending (as bytes: lower-case hex of equal width per byte orders the same), no
     * token list may be empty, and no quantity zero.
     */
    private UplcAst.Const parseValueLiteral() {
      final java.math.BigInteger qMax =
          java.math.BigInteger.ONE.shiftLeft(127).subtract(java.math.BigInteger.ONE);
      final java.math.BigInteger qMin = java.math.BigInteger.ONE.shiftLeft(127).negate();
      var assets = new java.util.TreeMap<String, java.util.SortedMap<String, BigInteger>>();
      expect(TokenType.LBRACKET);
      while (!current.is(TokenType.RBRACKET) && !current.is(TokenType.EOF)) {
        expect(TokenType.LPAREN);
        Token policyTok = current;
        expect(TokenType.BYTESTRING_LITERAL);
        byte[] policy = hexToBytes(policyTok.text);
        if (policy.length > 32) throw error("BLS value: currency symbol exceeds 32 bytes");
        String policyHex = java.util.HexFormat.of().formatHex(policy);
        if (canonicalValueLiterals
            && !assets.isEmpty()
            && policyHex.compareTo(assets.lastKey()) <= 0) {
          throw error("value: currency symbols not strictly ascending");
        }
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
          if (canonicalValueLiterals) {
            if (!inner.isEmpty() && tokenHex.compareTo(inner.lastKey()) <= 0) {
              throw error("value: token names not strictly ascending");
            }
            if (qty.signum() == 0) {
              throw error("value: zero quantity");
            }
          }
          BigInteger sum =
              inner.getOrDefault(tokenHex, BigInteger.ZERO).add(qty); // merge duplicates
          if (sum.compareTo(qMax) > 0 || sum.compareTo(qMin) < 0)
            throw error("value: merged quantity out of range [-2^127, 2^127-1]");
          inner.put(tokenHex, sum);
        }
        if (canonicalValueLiterals && inner.isEmpty()) {
          throw error("value: empty token list");
        }
        expect(TokenType.RBRACKET);
        expect(TokenType.RPAREN);
      }
      expect(TokenType.RBRACKET);
      // Canonicalize: drop zero quantities and then empty inner maps.
      var canon = new java.util.TreeMap<String, java.util.SortedMap<String, BigInteger>>();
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
          if (text.equals("I")
              || text.equals("B")
              || text.equals("Constr")
              || text.equals("List")
              || text.equals("Map")) {
            yield parseDataAtom();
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

    /**
     * Parse a Data constant: the hex form {@code #hex}, or a parenthesized constructor {@code (I
     * 42)} / {@code (B #..)} / {@code (Constr 0 [..])} / {@code (List [..])} / {@code (Map [..])}.
     * Delegates the constructor body to {@link #parseDataAtom()}.
     */
    private UplcAst.Const parseDataValue() {
      if (current.is(TokenType.BYTESTRING_LITERAL)) {
        Token lit = current;
        advance();
        return new UplcAst.Const.DataValue(hexToBytes(lit.text));
      }
      expect(TokenType.LPAREN);
      UplcAst.Const.DataValue value = parseDataAtom();
      expect(TokenType.RPAREN);
      return value;
    }

    /**
     * Parse one Data value positioned at its constructor NAME (the bare form, no surrounding
     * parens): {@code I 42}, {@code B #..}, {@code Constr n [..]}, {@code List [..]}, {@code Map
     * [..]}. The single Data grammar — every site that reads a Data value (top-level, map
     * key/value, Constr field, List item) routes through here, so the supported set never diverges
     * between positions (it used to: the parenthesized-child path supported only I/B/Constr,
     * silently rejecting a parenthesized Map/List).
     */
    private UplcAst.Const.DataValue parseDataAtom() {
      if (!current.is(TokenType.NAME)) {
        throw error("expected data constructor (I, B, Constr, Map, List), got " + current.type);
      }
      String dataCtor = current.text;
      advance();
      return switch (dataCtor) {
        case "I" -> {
          Token lit = current;
          expect(TokenType.INTEGER_LITERAL);
          yield new UplcAst.Const.DataValue(Builtins.encodeCborInteger(new BigInteger(lit.text)));
        }
        case "B" -> {
          Token lit = current;
          expect(TokenType.BYTESTRING_LITERAL);
          yield new UplcAst.Const.DataValue(Builtins.encodeCborByteString(hexToBytes(lit.text)));
        }
        case "Constr" -> {
          Token tagTok = current;
          expect(TokenType.INTEGER_LITERAL);
          BigInteger tag = new BigInteger(tagTok.text);
          var protoList = new UplcAst.Const.ProtoList(parseDataElementList());
          yield new UplcAst.Const.DataValue(Builtins.encodeCborConstr(tag, protoList));
        }
        case "List" -> {
          var protoList = new UplcAst.Const.ProtoList(parseDataElementList());
          yield new UplcAst.Const.DataValue(Builtins.encodeCborList(protoList));
        }
        case "Map" -> new UplcAst.Const.DataValue(Builtins.encodeCborMap(parseDataPairList()));
        default -> throw error("unknown data constructor: " + dataCtor);
      };
    }

    /**
     * Parse one Data element of a Constr field list or a List — either bare ({@code I 0}) or
     * parenthesized ({@code (I 0)}).
     */
    private UplcAst.Const.DataValue parseDataElement() {
      if (current.is(TokenType.LPAREN)) {
        advance();
        UplcAst.Const.DataValue value = parseDataAtom();
        expect(TokenType.RPAREN);
        return value;
      }
      return parseDataAtom();
    }

    /** Parse a bracketed {@code [elem elem ...]} list of Data elements. */
    private List<UplcAst.Const> parseDataElementList() {
      expect(TokenType.LBRACKET);
      List<UplcAst.Const> elems = new ArrayList<>();
      while (!current.is(TokenType.RBRACKET) && !current.is(TokenType.EOF)) {
        elems.add(parseDataElement());
      }
      expect(TokenType.RBRACKET);
      return elems;
    }

    /** Parse a bracketed {@code [(k v) (k v) ...]} list of Data map pairs (bare key and value). */
    private List<UplcAst.Const.ProtoPair> parseDataPairList() {
      expect(TokenType.LBRACKET);
      List<UplcAst.Const.ProtoPair> pairs = new ArrayList<>();
      while (!current.is(TokenType.RBRACKET) && !current.is(TokenType.EOF)) {
        expect(TokenType.LPAREN);
        UplcAst.Const.DataValue key = parseDataAtom();
        UplcAst.Const.DataValue val = parseDataAtom();
        expect(TokenType.RPAREN);
        pairs.add(new UplcAst.Const.ProtoPair(key, val));
      }
      expect(TokenType.RBRACKET);
      return pairs;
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
      if (programVersion == null
          || programVersion.major() < 1
          || (programVersion.major() == 1 && programVersion.minor() == 0)) {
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
      // case requires version >= 1.1.0, as constr does: plutus 1.71.0.0 (261766ad)
      // plutus-core/untyped-plutus-core/src/UntypedPlutusCore/Parser.hs:89-93 (`caseTerm`), the
      // same at 1.68.0.0 (:89-93) and 252301cb (:85-89).
      if (programVersion == null
          || programVersion.major() < 1
          || (programVersion.major() == 1 && programVersion.minor() == 0)) {
        throw error("case requires UPLC version >= 1.1.0, got " + programVersion);
      }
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

    /**
     * Peek ahead to check if we're at the start of an explicit-tag branch like {@code (0 x ...)}.
     */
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
      boolean hasBinding =
          current.type == TokenType.NAME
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
      if (tok.type == TokenType.INTEGER_LITERAL) {
        // A numeric token is a de Bruijn index, never a textual name (ZD232): one beyond the int
        // range is a parse error rather than a silently reinterpreted name. Variables are
        // 1-based, matching upstream checkScope (plutus-core
        // UntypedPlutusCore/Check/Scope.hs:40-44, i > 0 && i <= lvl), so 0 and negatives are
        // refused.
        int index;
        try {
          index = Integer.parseInt(tok.text);
        } catch (NumberFormatException e) {
          throw error("de Bruijn index out of range: " + tok.text);
        }
        if (index < 1) {
          throw error("de Bruijn index must be >= 1: " + tok.text);
        }
        return new UplcAst.Term.Variable(UplcAst.Name.deBruijn(index));
      }
      return new UplcAst.Term.Variable(UplcAst.Name.text(tok.text));
    }
  }

  // --- De Bruijn conversion -------------------------------------------------

  /** Convert a program with textual names to de Bruijn indices. */
  public static UplcAst.Program toDeBruijn(UplcAst.Program program) {
    return new UplcAst.Program(program.version(), toDeBruijn(program.term(), java.util.List.of()));
  }

  private static UplcAst.Term toDeBruijn(UplcAst.Term term, java.util.List<String> env) {
    return switch (term) {
      case UplcAst.Term.Variable(var name) -> {
        if (name.isDeBruijn()) yield term;
        int idx = env.indexOf(name.text());
        if (idx < 0) throw new IllegalArgumentException("Unbound variable: " + name.text());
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
      case UplcAst.Term.Delay(var body) -> new UplcAst.Term.Delay(toDeBruijn(body, env));
      case UplcAst.Term.Force(var body) -> new UplcAst.Term.Force(toDeBruijn(body, env));
      case UplcAst.Term.Constr(java.math.BigInteger tag, var fields) ->
          new UplcAst.Term.Constr(tag, fields.stream().map(f -> toDeBruijn(f, env)).toList());
      case UplcAst.Term.Case(var scrutinee, var branches) -> {
        var newScrutinee = toDeBruijn(scrutinee, env);
        var newBranches =
            branches.stream()
                .map(
                    b -> {
                      var branchEnv = new java.util.ArrayList<>(env);
                      for (var binding : b.bindings()) {
                        branchEnv.addFirst(binding.text());
                      }
                      var newBody = toDeBruijn(b.body(), branchEnv);
                      return new UplcAst.Term.Branch(b.constrTag(), b.bindings(), newBody);
                    })
                .toList();
        yield new UplcAst.Term.Case(newScrutinee, newBranches);
      }
      default -> term;
    };
  }
}
