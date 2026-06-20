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
