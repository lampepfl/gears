// Imported by `gears.async.io.node.host.NodeGlue`, as a `data:` URL the build makes of this file.

export function putFrom(socket, memory, offset, count) {
  if (socket.writableLength > 0) return -1;
  const chunk = Buffer.allocUnsafe(count);
  chunk.set(new Uint8Array(memory, offset, count));
  socket.write(chunk);
  return count;
}

export function sendFrom(socket, memory, offset, count, port, host, sent) {
  const packet = Buffer.allocUnsafe(count);
  packet.set(new Uint8Array(memory, offset, count));
  if (host === undefined) socket.send(packet, sent);
  else socket.send(packet, port, host, sent);
}

export function put(socket, chunk) {
  socket.write(chunk);
}

export function copyIn(chunk, from, count, memory, offset) {
  let source = chunk;
  if (from !== 0 || count !== chunk.length) source = chunk.subarray(from, from + count);
  new Uint8Array(memory, offset, count).set(source);
}

export function copyOut(memory, offset, count, chunk, at) {
  chunk.set(new Uint8Array(memory, offset, count), at);
}

// pour, spill: bytes 32 at a call, as eight words whose first byte is the lowest, whichever way this machine keeps a
// word: every word is read and written through a `DataView`, told so.
const scratch = new ArrayBuffer(32);
const words = new DataView(scratch);
const wordBytes = new Uint8Array(scratch);

export function pour(chunk, at, count, a, b, c, d, e, f, g, h) {
  words.setInt32(0, a, true);
  words.setInt32(4, b, true);
  words.setInt32(8, c, true);
  words.setInt32(12, d, true);
  words.setInt32(16, e, true);
  words.setInt32(20, f, true);
  words.setInt32(24, g, true);
  words.setInt32(28, h, true);
  if (count === 32) chunk.set(wordBytes, at);
  else chunk.set(wordBytes.subarray(0, count), at);
}

export function spill(chunk, from, count, into) {
  const view = new DataView(chunk.buffer, chunk.byteOffset + from, count);
  let at = 0;
  for (; count - at >= 32; at += 32)
    into(
      view.getInt32(at, true),
      view.getInt32(at + 4, true),
      view.getInt32(at + 8, true),
      view.getInt32(at + 12, true),
      view.getInt32(at + 16, true),
      view.getInt32(at + 20, true),
      view.getInt32(at + 24, true),
      view.getInt32(at + 28, true)
    );
  if (at < count) {
    wordBytes.fill(0);
    wordBytes.set(chunk.subarray(from + at, from + count));
    into(
      words.getInt32(0, true),
      words.getInt32(4, true),
      words.getInt32(8, true),
      words.getInt32(12, true),
      words.getInt32(16, true),
      words.getInt32(20, true),
      words.getInt32(24, true),
      words.getInt32(28, true)
    );
  }
}

export function allocate(n) {
  return Buffer.allocUnsafe(n);
}
