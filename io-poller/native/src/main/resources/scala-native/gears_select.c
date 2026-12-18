// `select` helper for `gears.async.io.posix.FifoWatcher` (macOS only).
//
// On macOS, `select` is the only syscall that reports EOF when a FIFO's writer closes; other platforms report FIFO EOF
// through their native event loops directly, so this file compiles to nothing outside macOS.
//
// Defining `_DARWIN_UNLIMITED_SELECT` maps `select` to `select$DARWIN_EXTSN`, lifting the `FD_SETSIZE` limit so
// heap-allocated descriptor sets of arbitrary size can be watched.
#if defined(__APPLE__)
#define _DARWIN_UNLIMITED_SELECT 1
#include <errno.h>
#include <stdint.h>
#include <stdlib.h>
#include <sys/ioctl.h>
#include <sys/select.h>

// Blocks until at least one of the `count` descriptors in `fds` is reported readable by `select`.
//
// On success, populates `ready[i]` for each `fds[i]`:
//   - 0: not readable
//   - 1: readable with 0 bytes available (EOF, e.g. a FIFO whose writer closed)
//   - 2: readable with bytes available (`FIONREAD > 0`)
//
// Returns the number of ready descriptors from `select`, or -1 on error with `errno` set.
int gears_select_readable(const int *fds, int count, int *ready) {
  int max = -1;
  for (int i = 0; i < count; i++) {
    if (fds[i] < 0) {
      errno = EBADF;
      return -1;
    }
    if (fds[i] > max) max = fds[i];
  }
  if (max < 0) return 0;
  // macOS `fd_set` stores descriptors as a bitmap of 32-bit words (bit `fd % 32` of word `fd / 32`).
  size_t words = (size_t)max / 32 + 1;
  uint32_t *set = calloc(words, sizeof(uint32_t));
  if (set == NULL) return -1;
  for (int i = 0; i < count; i++) set[fds[i] / 32] |= 1u << (fds[i] % 32);

  int n = select(max + 1, (fd_set *)set, NULL, NULL, NULL);
  if (n >= 0)
    for (int i = 0; i < count; i++) {
      ready[i] = (set[fds[i] / 32] >> (fds[i] % 32)) & 1;
      int bytes = 0;
      if (ready[i] && ioctl(fds[i], FIONREAD, &bytes) == 0 && bytes > 0) ready[i] = 2;
    }
  int saved = errno;
  free(set);
  errno = saved;
  return n;
}
#endif
