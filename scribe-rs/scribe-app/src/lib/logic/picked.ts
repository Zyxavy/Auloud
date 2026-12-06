// Decoder for the `pick_book` answer: 4-byte big-endian name length, name, file bytes.
// An empty answer means the user cancelled.
export interface PickedBook {
  name: string;
  bytes: ArrayBuffer;
}

export function unframe(buf: ArrayBuffer): PickedBook | null {
  if (buf.byteLength === 0) return null;
  const nameLen = new DataView(buf).getUint32(0);
  if (4 + nameLen > buf.byteLength) throw new Error("malformed pick_book answer");
  const name = new TextDecoder().decode(new Uint8Array(buf, 4, nameLen));
  return { name, bytes: buf.slice(4 + nameLen) };
}
