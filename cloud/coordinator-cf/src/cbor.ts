// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Minimal definite-length CBOR (uint, byte/text string, array) — enough for the claim RPC, and
// matching bean's CborWriter/CborReader (sentry-event ClaimCodec) so the wire is identical.

export class CborReader {
  pos = 0;
  constructor(private readonly buf: Uint8Array) {}

  private head(): [number, number] {
    const b = this.buf[this.pos++];
    const major = b >> 5;
    const ai = b & 0x1f;
    let val: number;
    if (ai < 24) val = ai;
    else if (ai === 24) val = this.buf[this.pos++];
    else if (ai === 25) {
      val = (this.buf[this.pos] << 8) | this.buf[this.pos + 1];
      this.pos += 2;
    } else if (ai === 26) {
      val =
        ((this.buf[this.pos] << 24) |
          (this.buf[this.pos + 1] << 16) |
          (this.buf[this.pos + 2] << 8) |
          this.buf[this.pos + 3]) >>>
        0;
      this.pos += 4;
    } else if (ai === 27) {
      let v = 0n;
      for (let i = 0; i < 8; i++) v = (v << 8n) | BigInt(this.buf[this.pos++]);
      val = Number(v); // our values (expiries) fit in a double
    } else throw new Error("cbor: unsupported additional-info " + ai);
    return [major, val];
  }

  readArrayHeader(): number {
    const [m, v] = this.head();
    if (m !== 4) throw new Error("cbor: expected array");
    return v;
  }
  readUInt(): number {
    const [m, v] = this.head();
    if (m !== 0) throw new Error("cbor: expected uint");
    return v;
  }
  readBytes(): Uint8Array {
    const [m, len] = this.head();
    if (m !== 2) throw new Error("cbor: expected byte string");
    const b = this.buf.slice(this.pos, this.pos + len);
    this.pos += len;
    return b;
  }
  readText(): string {
    const [m, len] = this.head();
    if (m !== 3) throw new Error("cbor: expected text string");
    const b = this.buf.slice(this.pos, this.pos + len);
    this.pos += len;
    return new TextDecoder().decode(b);
  }

  /** The major type of the next item WITHOUT consuming it (for optional-wrapper detection). */
  peekMajor(): number {
    return this.buf[this.pos] >> 5;
  }

  /**
   * Unwrap one CBOR-in-CBOR value ({@code #6.24(bstr .cbor …)}) — read the tag header and return the
   * tagged byte string's contents (the inner CBOR), matching bean's {@code CborReader.readCborInCbor}
   * / {@code BlockView} tag-24 unwrap. Used to strip the BlockFetch/Serialised wrapper before reading
   * the era-tagged block array.
   */
  readCborInCbor(): Uint8Array {
    const [major] = this.head(); // the tag (major 6); its number (24) is not needed downstream
    if (major !== 6) throw new Error("cbor: expected a tag for CBOR-in-CBOR");
    return this.readBytes(); // the tagged byte string's contents = the inner CBOR item
  }

  /**
   * The raw bytes of the next CBOR item, verbatim (advancing past it). Used to extract a
   * transaction's {@code body} element for a byte-exact txid recompute — the id is
   * {@code Blake2b-256} of these exact bytes, so slicing (never re-encoding) is essential.
   */
  readRawItem(): Uint8Array {
    const start = this.pos;
    this.skipValue();
    return this.buf.slice(start, this.pos);
  }

  /**
   * Advance {@code pos} past exactly one CBOR item of ANY type — a general, structure-only skipper
   * (no value semantics). Handles every major type, both definite and indefinite length, nested
   * containers, tags, and simple/float payloads; a wrong byte boundary here would mis-hash the tx
   * body, so it must be complete. Throws on malformed / unsupported input (fail-closed).
   */
  skipValue(): void {
    const ib = this.buf[this.pos++];
    const major = ib >> 5;
    const ai = ib & 0x1f;

    // Indefinite length (ai=31): valid for byte/text strings (2,3), arrays (4), maps (5) — a run of
    // items (map = pairs) terminated by the break stop-code (0xff).
    if (ai === 31) {
      if (major < 2 || major > 5) throw new Error("cbor skip: bad indefinite major " + major);
      while (this.buf[this.pos] !== 0xff) {
        this.skipValue();
        if (major === 5) this.skipValue(); // map: skip the value of each key→value pair too
      }
      this.pos++; // consume the 0xff break
      return;
    }

    // Definite length argument (bytes consumed by the header itself).
    let arg = 0;
    if (ai < 24) arg = ai;
    else if (ai === 24) arg = this.buf[this.pos++];
    else if (ai === 25) {
      arg = (this.buf[this.pos] << 8) | this.buf[this.pos + 1];
      this.pos += 2;
    } else if (ai === 26) {
      arg =
        ((this.buf[this.pos] << 24) |
          (this.buf[this.pos + 1] << 16) |
          (this.buf[this.pos + 2] << 8) |
          this.buf[this.pos + 3]) >>>
        0;
      this.pos += 4;
    } else if (ai === 27) {
      let v = 0n;
      for (let i = 0; i < 8; i++) v = (v << 8n) | BigInt(this.buf[this.pos++]);
      arg = Number(v);
    } else {
      throw new Error("cbor skip: reserved additional-info " + ai);
    }

    switch (major) {
      case 0: // unsigned int — value is the argument, no further bytes
      case 1: // negative int — ditto
      case 7: // simple / float — the argument already consumed any 1/2/4/8-byte payload
        return;
      case 2: // byte string — `arg` payload bytes follow
      case 3: // text string
        this.pos += arg;
        return;
      case 4: // array — `arg` items follow
        for (let i = 0; i < arg; i++) this.skipValue();
        return;
      case 5: // map — `arg` key→value pairs follow
        for (let i = 0; i < arg; i++) {
          this.skipValue();
          this.skipValue();
        }
        return;
      case 6: // tag — one tagged item follows
        this.skipValue();
        return;
      default:
        throw new Error("cbor skip: bad major " + major);
    }
  }
}

export class CborWriter {
  private bytes: number[] = [];

  private head(major: number, value: number): void {
    const mt = major << 5;
    if (value < 24) this.bytes.push(mt | value);
    else if (value < 0x100) this.bytes.push(mt | 24, value);
    else if (value < 0x10000) this.bytes.push(mt | 25, value >> 8, value & 0xff);
    else if (value < 0x100000000)
      this.bytes.push(mt | 26, (value >>> 24) & 0xff, (value >>> 16) & 0xff, (value >>> 8) & 0xff, value & 0xff);
    else {
      const v = BigInt(value);
      this.bytes.push(mt | 27);
      for (let i = 7; i >= 0; i--) this.bytes.push(Number((v >> BigInt(i * 8)) & 0xffn));
    }
  }

  writeArrayHeader(n: number): this {
    this.head(4, n);
    return this;
  }
  writeUInt(n: number): this {
    this.head(0, n);
    return this;
  }
  writeBytes(b: Uint8Array): this {
    this.head(2, b.length);
    for (const x of b) this.bytes.push(x);
    return this;
  }
  writeText(s: string): this {
    const b = new TextEncoder().encode(s);
    this.head(3, b.length);
    for (const x of b) this.bytes.push(x);
    return this;
  }
  toBytes(): Uint8Array {
    return new Uint8Array(this.bytes);
  }
}
