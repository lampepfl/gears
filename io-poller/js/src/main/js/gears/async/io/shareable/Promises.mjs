// Imported by `gears.async.io.shareable.Promises`, as a `data:` URL the build makes of this file.

export function make() {
  let resolve;
  const promise = new Promise((r) => {
    resolve = r;
  });
  promise.gearsResolve = resolve;
  return promise;
}

export function resolve(promise, item) {
  promise.gearsResolve(item);
}
