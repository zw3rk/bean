#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>

#if defined(__APPLE__)
#include <unistd.h>
#elif defined(__linux__)
#include <sys/syscall.h>
#include <unistd.h>
#else
#error "rename-no-replace supports Darwin and Linux only"
#endif

static int
rename_exclusive(const char *source, const char *destination)
{
#if defined(__APPLE__)
  return renameatx_np(AT_FDCWD, source, AT_FDCWD, destination, RENAME_EXCL);
#elif defined(__linux__)
  return syscall(SYS_renameat2, AT_FDCWD, source, AT_FDCWD, destination,
                 RENAME_NOREPLACE);
#endif
}

static int
rename_exchange(const char *source, const char *destination)
{
#if defined(__APPLE__)
  return renameatx_np(AT_FDCWD, source, AT_FDCWD, destination, RENAME_SWAP);
#elif defined(__linux__)
  return syscall(SYS_renameat2, AT_FDCWD, source, AT_FDCWD, destination,
                 RENAME_EXCHANGE);
#endif
}

static int
parse_identity(const char *encoded, unsigned long long *device,
               unsigned long long *inode)
{
  char trailing;
  return sscanf(encoded, "%llu:%llu%c", device, inode, &trailing) == 2 ? 0 : -1;
}

static int
open_exact(const char *path, const char *encoded_identity, int require_directory,
           struct stat *opened)
{
  unsigned long long expected_dev;
  unsigned long long expected_ino;
  if (parse_identity(encoded_identity, &expected_dev, &expected_ino) != 0) {
    fprintf(stderr, "rename-no-replace: malformed expected identity\n");
    return -1;
  }
  int open_flags = O_RDONLY;
#ifdef O_DIRECTORY
  if (require_directory) {
    open_flags |= O_DIRECTORY;
  }
#endif
#ifdef O_NOFOLLOW
  open_flags |= O_NOFOLLOW;
#endif
#ifdef O_CLOEXEC
  open_flags |= O_CLOEXEC;
#endif
  int descriptor = open(path, open_flags);
  struct stat named;
  if (descriptor < 0 || fstat(descriptor, opened) != 0 ||
      lstat(path, &named) != 0) {
    if (descriptor >= 0) {
      close(descriptor);
    }
    return -1;
  }
  if ((require_directory && !S_ISDIR(opened->st_mode)) ||
      (!require_directory && !S_ISREG(opened->st_mode)) ||
      opened->st_dev != named.st_dev || opened->st_ino != named.st_ino ||
      (unsigned long long)opened->st_dev != expected_dev ||
      (unsigned long long)opened->st_ino != expected_ino) {
    close(descriptor);
    return -1;
  }
  return descriptor;
}

static int
named_as(const char *path, const struct stat *expected, int require_directory)
{
  struct stat named;
  return lstat(path, &named) == 0 &&
         ((require_directory && S_ISDIR(named.st_mode)) ||
          (!require_directory && S_ISREG(named.st_mode))) &&
         named.st_dev == expected->st_dev && named.st_ino == expected->st_ino;
}

int
main(int argc, char **argv)
{
  if (argc != 5 && argc != 6) {
    fprintf(stderr,
            "usage: rename-no-replace --no-replace-directory|--no-replace-file "
            "SOURCE DESTINATION EXPECTED_DEV:INO\n"
            "       rename-no-replace --exchange-file SOURCE DESTINATION "
            "EXPECTED_SOURCE_DEV:INO EXPECTED_DESTINATION_DEV:INO\n");
    return 2;
  }

  struct stat opened;
  if (argc == 5 &&
      (strcmp(argv[1], "--no-replace-directory") == 0 ||
       strcmp(argv[1], "--no-replace-file") == 0)) {
    int require_directory = strcmp(argv[1], "--no-replace-directory") == 0;
    int source_fd = open_exact(argv[2], argv[4], require_directory, &opened);
    if (source_fd < 0) {
      fprintf(stderr,
              "rename-no-replace: source identity differs from authority\n");
      return 4;
    }

    if (rename_exclusive(argv[2], argv[3]) == 0) {
      if (named_as(argv[3], &opened, require_directory)) {
        close(source_fd);
        return 0;
      }
      fprintf(stderr,
              "rename-no-replace: source changed during rename; restoring\n");
      if (rename_exclusive(argv[3], argv[2]) != 0) {
        perror("rename-no-replace: exact-source restoration failed");
      }
      close(source_fd);
      return 4;
    }
    int error = errno;
    close(source_fd);
    perror("rename-no-replace");
    if (error == ENOSYS || error == EINVAL) {
      fprintf(stderr,
              "rename-no-replace: no supported no-replace rename syscall\n");
    }
    return error == EEXIST ? 3 : 1;
  }

  if (argc == 6 && strcmp(argv[1], "--exchange-file") == 0) {
    struct stat destination_opened;
    int source_fd = open_exact(argv[2], argv[4], 0, &opened);
    int destination_fd =
        open_exact(argv[3], argv[5], 0, &destination_opened);
    if (source_fd < 0 || destination_fd < 0) {
      if (source_fd >= 0) {
        close(source_fd);
      }
      if (destination_fd >= 0) {
        close(destination_fd);
      }
      fprintf(stderr,
              "rename-no-replace: exchange identity differs from authority\n");
      return 4;
    }
    int exchange_result = rename_exchange(argv[2], argv[3]);
    int error = errno;
    if (exchange_result == 0) {
      if (named_as(argv[3], &opened, 0) &&
          named_as(argv[2], &destination_opened, 0)) {
        close(source_fd);
        close(destination_fd);
        return 0;
      }
      fprintf(stderr,
              "rename-no-replace: exchange operand changed; restoring\n");
      if (rename_exchange(argv[2], argv[3]) != 0) {
        perror("rename-no-replace: exchange restoration failed");
      }
      close(source_fd);
      close(destination_fd);
      return 4;
    }
    close(source_fd);
    close(destination_fd);
    errno = error;
    perror("rename-no-replace");
    if (error == ENOSYS || error == EINVAL) {
      fprintf(stderr,
              "rename-no-replace: no supported exchange rename syscall\n");
    }
    return 4;
  }

  fprintf(stderr, "rename-no-replace: invalid operation\n");
  return 2;
}
