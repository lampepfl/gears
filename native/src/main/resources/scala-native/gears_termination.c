// How `gears.async.io.internal.TerminationSignals` hears the signals that tell the process to end (Scala Native, POSIX).
//
// A signal's handler runs on whichever thread the signal interrupts, in the middle of whatever that thread was doing,
// so it may only do what is async-signal-safe, and it is C so that nothing of the Scala Native runtime runs in it. A
// thread of the program's waits in `gears_termination_wait` for the number of a signal that was sent.
//
// With kqueue (macOS, the BSDs) the handler does nothing, and the signals are a filter of a kqueue that the thread
// waits on. The kernel tells the queue of a signal when it is sent to the process, whether or not a thread has it
// blocked just then: Scala Native's collector blocks SIGINT and SIGTERM while it collects, and one sent meanwhile
// never reaches a handler (scala-native/scala-native#5802).
//
// Elsewhere the handler writes the signal's number to a pipe and returns, and the thread reads the pipe.
//
// A signal that the process ignores stays ignored. A handler, and not ignoring, is what keeps the others from ending
// the process: what is ignored stays so in the processes this one starts.
#if defined(__APPLE__) || defined(__FreeBSD__) || defined(__NetBSD__) || defined(__OpenBSD__) ||                       \
    defined(__DragonFly__)
#define GEARS_TERMINATION_KQUEUE 1
#elif defined(__unix__)
// Compiled as strict C, a C library declares what is POSIX's only where it is asked for.
#define _POSIX_C_SOURCE 200809L
#endif

#if defined(__unix__) || defined(__APPLE__)
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <unistd.h>

static int gears_termination_close_on_exec(int fd) {
  int flags = fcntl(fd, F_GETFD);
  return flags == -1 ? -1 : fcntl(fd, F_SETFD, flags | FD_CLOEXEC);
}

// Whether the process takes `sig` at all; gives it `handler` if so.
static int gears_termination_handle(int sig, void (*handler)(int)) {
  struct sigaction current;
  if (sigaction(sig, NULL, &current) != 0 || current.sa_handler == SIG_IGN) return 0;
  struct sigaction action;
  sigemptyset(&action.sa_mask);
  action.sa_handler = handler;
  action.sa_flags = SA_RESTART;
  return sigaction(sig, &action, NULL) == 0;
}

#if defined(GEARS_TERMINATION_KQUEUE)
#include <sys/event.h>

static int gears_termination_queue = -1;

static void gears_termination_handler(int sig) { (void)sig; }

// Starts listening for each of the `count` signals in `signals`. Returns 0, or -1 on error.
int gears_termination_listen(const int *signals, int count) {
  int queue = kqueue();
  if (queue < 0) return -1;
  if (gears_termination_close_on_exec(queue) == -1) {
    close(queue);
    return -1;
  }
  for (int i = 0; i < count; i++) {
    if (!gears_termination_handle(signals[i], gears_termination_handler)) continue;
    struct kevent change;
    EV_SET(&change, signals[i], EVFILT_SIGNAL, EV_ADD, 0, 0, NULL);
    kevent(queue, &change, 1, NULL, 0, NULL);
  }
  gears_termination_queue = queue;
  return 0;
}

// Blocks until one of the signals is sent to the process. Returns its number, or -1 on error.
int gears_termination_wait(void) {
  struct kevent event;
  for (;;) {
    int n = kevent(gears_termination_queue, NULL, 0, &event, 1, NULL);
    if (n == 1) {
      // The queue is told of a signal whoever handles it. If the application has since given it a handler of its own,
      // or ignores it, the signal is the application's.
      struct sigaction current;
      if (sigaction((int)event.ident, NULL, &current) == 0 && current.sa_handler == gears_termination_handler)
        return (int)event.ident;
    } else if (n < 0 && errno != EINTR) return -1;
  }
}

#else

static int gears_termination_read_end = -1;
static int gears_termination_write_end = -1;

static void gears_termination_handler(int sig) {
  int saved = errno;
  unsigned char number = (unsigned char)sig;
  // The pipe does not block: if it is full, signals enough have been written to it.
  ssize_t written = write(gears_termination_write_end, &number, 1);
  (void)written;
  errno = saved;
}

// Starts listening for each of the `count` signals in `signals`. Returns 0, or -1 on error.
int gears_termination_listen(const int *signals, int count) {
  int ends[2];
  if (pipe(ends) != 0) return -1;
  int status = fcntl(ends[1], F_GETFL);
  if (gears_termination_close_on_exec(ends[0]) == -1 || gears_termination_close_on_exec(ends[1]) == -1 ||
      status == -1 || fcntl(ends[1], F_SETFL, status | O_NONBLOCK) == -1) {
    close(ends[0]);
    close(ends[1]);
    return -1;
  }
  gears_termination_read_end = ends[0];
  gears_termination_write_end = ends[1];
  for (int i = 0; i < count; i++) gears_termination_handle(signals[i], gears_termination_handler);
  return 0;
}

// Blocks until one of the signals is sent to the process. Returns its number, or -1 on error.
int gears_termination_wait(void) {
  unsigned char number;
  for (;;) {
    ssize_t n = read(gears_termination_read_end, &number, 1);
    if (n == 1) return (int)number;
    if (n < 0 && errno != EINTR) return -1;
  }
}

#endif
#else
int gears_termination_listen(const int *signals, int count) {
  (void)signals;
  (void)count;
  return -1;
}
int gears_termination_wait(void) { return -1; }
#endif
