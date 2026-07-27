#include <errno.h>
#include <fcntl.h>
#include <stdio.h>

#if defined(__APPLE__)
#include <unistd.h>
#elif defined(__linux__)
#include <sys/syscall.h>
#include <unistd.h>
#else
#error "rename-no-replace supports Darwin and Linux only"
#endif

int
main(int argc, char **argv)
{
  if (argc != 3) {
    fprintf(stderr, "usage: rename-no-replace SOURCE DESTINATION\n");
    return 2;
  }

#if defined(__APPLE__)
  if (renameatx_np(AT_FDCWD, argv[1], AT_FDCWD, argv[2], RENAME_EXCL) == 0) {
    return 0;
  }
#elif defined(__linux__)
  if (syscall(SYS_renameat2, AT_FDCWD, argv[1], AT_FDCWD, argv[2],
              RENAME_NOREPLACE) == 0) {
    return 0;
  }
#endif

  int error = errno;
  perror("rename-no-replace");
  if (error == ENOSYS || error == EINVAL) {
    fprintf(stderr, "rename-no-replace: no supported no-replace rename syscall\n");
  }
  return error == EEXIST ? 3 : 1;
}
