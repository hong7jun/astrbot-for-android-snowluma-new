'use strict';

function markBroken(stream) {
  if (stream.__snowlumaPipeBroken) return;
  stream.__snowlumaPipeBroken = true;
  stream.write = function write(chunk, encoding, callback) {
    const done = typeof encoding === 'function' ? encoding : callback;
    if (typeof done === 'function') {
      process.nextTick(() => {
        try {
          done();
        } catch (_) {
          // A failed callback must not become another uncaught output path.
        }
      });
    }
    return true;
  };
}

for (const stream of [process.stdout, process.stderr]) {
  stream.on('error', (error) => {
    if (error && (error.code === 'EPIPE' || error.code === 'ERR_STREAM_DESTROYED')) {
      markBroken(stream);
      return;
    }
    process.nextTick(() => {
      throw error;
    });
  });
}
