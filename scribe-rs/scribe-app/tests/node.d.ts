// Only the Node APIs used by the tests. The desktop lockfile does not include @types/node.
declare module "node:test" {
  export function test(name: string, run: () => void | Promise<void>): void;
  export default test;
}

declare module "node:assert/strict" {
  interface Assert {
    equal(actual: unknown, expected: unknown, message?: string): void;
    deepEqual(actual: unknown, expected: unknown, message?: string): void;
    notEqual(actual: unknown, expected: unknown, message?: string): void;
    ok(value: unknown, message?: string): asserts value;
    match(value: string, pattern: RegExp, message?: string): void;
    throws(run: () => unknown, pattern?: RegExp): void;
    rejects(run: Promise<unknown> | (() => Promise<unknown>), check?: RegExp | ((error: unknown) => boolean)): Promise<void>;
  }
  const assert: Assert;
  export default assert;
}

declare module "node:fs" {
  export function readFileSync(path: URL, encoding: "utf8"): string;
}

interface Buffer extends Uint8Array {
  write(text: string, offset: number): number;
  writeUInt16LE(value: number, offset: number): number;
  writeUInt32LE(value: number, offset: number): number;
}
declare const Buffer: {
  alloc(size: number): Buffer;
  from(text: string): Buffer;
};
