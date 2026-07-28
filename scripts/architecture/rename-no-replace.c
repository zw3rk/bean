#define _GNU_SOURCE

#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#if defined(__APPLE__)
#elif defined(__linux__)
#include <linux/fs.h>
#include <sys/syscall.h>
#else
#error "rename-no-replace supports Darwin and Linux only"
#endif

enum operation_kind {
  OP_NO_REPLACE_DIRECTORY,
  OP_NO_REPLACE_FILE,
  OP_EXCHANGE_FILE
};

struct prepared_operation {
  enum operation_kind kind;
  int source_parent_fd;
  int destination_parent_fd;
  int source_fd;
  int destination_fd;
  char *source_parent;
  char *destination_parent;
  char *source_name;
  char *destination_name;
  struct stat source_parent_stat;
  struct stat destination_parent_stat;
  struct stat source_stat;
  struct stat destination_stat;
};

static int
parse_identity(const char *encoded, unsigned long long *device,
               unsigned long long *inode)
{
  char trailing;
  return sscanf(encoded, "%llu:%llu%c", device, inode, &trailing) == 2 ? 0 : -1;
}

static int
split_path(const char *path, char **parent, char **name)
{
  const char *slash = strrchr(path, '/');
  if (slash == NULL || slash[1] == '\0') {
    return -1;
  }
  if (slash == path) {
    *parent = strdup("/");
  } else {
    size_t parent_length = (size_t)(slash - path);
    *parent = malloc(parent_length + 1);
    if (*parent != NULL) {
      memcpy(*parent, path, parent_length);
      (*parent)[parent_length] = '\0';
    }
  }
  *name = strdup(slash + 1);
  if (*parent == NULL || *name == NULL) {
    free(*parent);
    free(*name);
    *parent = NULL;
    *name = NULL;
    return -1;
  }
  return 0;
}

static int
same_identity(const struct stat *actual, const struct stat *expected)
{
  return actual->st_dev == expected->st_dev && actual->st_ino == expected->st_ino;
}

static int
identity_matches_encoded(const struct stat *actual, const char *encoded)
{
  unsigned long long expected_dev;
  unsigned long long expected_ino;
  return parse_identity(encoded, &expected_dev, &expected_ino) == 0 &&
         (unsigned long long)actual->st_dev == expected_dev &&
         (unsigned long long)actual->st_ino == expected_ino;
}

static int
open_parent_exact(const char *path, const char *expected_identity,
                  int *descriptor, struct stat *opened)
{
  int flags = O_RDONLY;
#ifdef O_DIRECTORY
  flags |= O_DIRECTORY;
#endif
#ifdef O_NOFOLLOW
  flags |= O_NOFOLLOW;
#endif
#ifdef O_CLOEXEC
  flags |= O_CLOEXEC;
#endif
  *descriptor = open(path, flags);
  struct stat named;
  if (*descriptor < 0 || fstat(*descriptor, opened) != 0 ||
      lstat(path, &named) != 0) {
    if (*descriptor >= 0) {
      close(*descriptor);
      *descriptor = -1;
    }
    return -1;
  }
  if (!S_ISDIR(opened->st_mode) || !same_identity(opened, &named) ||
      !identity_matches_encoded(opened, expected_identity)) {
    close(*descriptor);
    *descriptor = -1;
    return -1;
  }
  return 0;
}

static int
open_child_exact(int parent_fd, const char *name, const char *expected_identity,
                 int require_directory, int *descriptor, struct stat *opened)
{
  int flags = O_RDONLY | O_NONBLOCK;
#ifdef O_DIRECTORY
  if (require_directory) {
    flags |= O_DIRECTORY;
  }
#endif
#ifdef O_NOFOLLOW
  flags |= O_NOFOLLOW;
#endif
#ifdef O_CLOEXEC
  flags |= O_CLOEXEC;
#endif
  *descriptor = openat(parent_fd, name, flags);
  struct stat named;
  if (*descriptor < 0 || fstat(*descriptor, opened) != 0 ||
      fstatat(parent_fd, name, &named, AT_SYMLINK_NOFOLLOW) != 0) {
    if (*descriptor >= 0) {
      close(*descriptor);
      *descriptor = -1;
    }
    return -1;
  }
  if ((require_directory && !S_ISDIR(opened->st_mode)) ||
      (!require_directory && !S_ISREG(opened->st_mode)) ||
      (!require_directory && opened->st_nlink != 1) ||
      !same_identity(opened, &named) ||
      !identity_matches_encoded(opened, expected_identity)) {
    close(*descriptor);
    *descriptor = -1;
    return -1;
  }
  return 0;
}

static int
named_parent_as(const char *path, const struct stat *expected)
{
  struct stat named;
  return lstat(path, &named) == 0 && S_ISDIR(named.st_mode) &&
         same_identity(&named, expected);
}

static int
named_child_as(int parent_fd, const char *name, const struct stat *expected,
               int require_directory)
{
  struct stat named;
  return fstatat(parent_fd, name, &named, AT_SYMLINK_NOFOLLOW) == 0 &&
         ((require_directory && S_ISDIR(named.st_mode)) ||
          (!require_directory && S_ISREG(named.st_mode))) &&
         (require_directory || named.st_nlink == 1) &&
         same_identity(&named, expected);
}

static int
named_child_absent(int parent_fd, const char *name)
{
  struct stat named;
  if (fstatat(parent_fd, name, &named, AT_SYMLINK_NOFOLLOW) == 0) {
    return 0;
  }
  return errno == ENOENT;
}

static int
rename_exclusive(int source_parent_fd, const char *source_name,
                 int destination_parent_fd, const char *destination_name)
{
#if defined(__APPLE__)
  return renameatx_np(source_parent_fd, source_name, destination_parent_fd,
                      destination_name, RENAME_EXCL);
#elif defined(__linux__)
  return (int)syscall(SYS_renameat2, source_parent_fd, source_name,
                      destination_parent_fd, destination_name,
                      RENAME_NOREPLACE);
#endif
}

static int
rename_exchange(int source_parent_fd, const char *source_name,
                int destination_parent_fd, const char *destination_name)
{
#if defined(__APPLE__)
  return renameatx_np(source_parent_fd, source_name, destination_parent_fd,
                      destination_name, RENAME_SWAP);
#elif defined(__linux__)
  return (int)syscall(SYS_renameat2, source_parent_fd, source_name,
                      destination_parent_fd, destination_name, RENAME_EXCHANGE);
#endif
}

#ifdef RENAME_NO_REPLACE_TESTING
static int
test_after_exchange_barrier(void)
{
  const char *ready = getenv("BEAN_RENAME_TEST_AFTER_EXCHANGE_READY");
  const char *release = getenv("BEAN_RENAME_TEST_AFTER_EXCHANGE_RELEASE");
  if (ready == NULL && release == NULL) {
    return 0;
  }
  if (ready == NULL || release == NULL) {
    return -1;
  }
  int descriptor =
      open(ready, O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
  if (descriptor < 0) {
    return -1;
  }
  if (write(descriptor, "ready\n", 6) != 6) {
    close(descriptor);
    return -1;
  }
  if (close(descriptor) != 0) {
    return -1;
  }
  for (;;) {
    struct stat released;
    if (lstat(release, &released) == 0) {
      return 0;
    }
    if (errno != ENOENT || usleep(1000) != 0) {
      return -1;
    }
  }
}
#endif

static void
close_prepared(struct prepared_operation *operation)
{
  if (operation->source_fd >= 0) {
    close(operation->source_fd);
  }
  if (operation->destination_fd >= 0) {
    close(operation->destination_fd);
  }
  if (operation->source_parent_fd >= 0) {
    close(operation->source_parent_fd);
  }
  if (operation->destination_parent_fd >= 0) {
    close(operation->destination_parent_fd);
  }
  free(operation->source_parent);
  free(operation->destination_parent);
  free(operation->source_name);
  free(operation->destination_name);
  memset(operation, 0, sizeof(*operation));
  operation->source_parent_fd = -1;
  operation->destination_parent_fd = -1;
  operation->source_fd = -1;
  operation->destination_fd = -1;
}

static int
prepare_operation(struct prepared_operation *operation, const char *mode,
                  const char *source, const char *destination,
                  const char *expected_source,
                  const char *expected_destination,
                  const char *expected_source_parent,
                  const char *expected_destination_parent)
{
  memset(operation, 0, sizeof(*operation));
  operation->source_parent_fd = -1;
  operation->destination_parent_fd = -1;
  operation->source_fd = -1;
  operation->destination_fd = -1;
  int require_directory;
  if (strcmp(mode, "--no-replace-directory") == 0) {
    operation->kind = OP_NO_REPLACE_DIRECTORY;
    require_directory = 1;
  } else if (strcmp(mode, "--no-replace-file") == 0) {
    operation->kind = OP_NO_REPLACE_FILE;
    require_directory = 0;
  } else if (strcmp(mode, "--exchange-file") == 0) {
    operation->kind = OP_EXCHANGE_FILE;
    require_directory = 0;
  } else {
    fprintf(stderr, "rename-no-replace: invalid operation\n");
    return 2;
  }
  if (split_path(source, &operation->source_parent,
                 &operation->source_name) != 0 ||
      split_path(destination, &operation->destination_parent,
                 &operation->destination_name) != 0) {
    fprintf(stderr, "rename-no-replace: invalid source or destination path\n");
    close_prepared(operation);
    return 4;
  }
  if (open_parent_exact(operation->source_parent, expected_source_parent,
                        &operation->source_parent_fd,
                        &operation->source_parent_stat) != 0 ||
      open_parent_exact(operation->destination_parent,
                        expected_destination_parent,
                        &operation->destination_parent_fd,
                        &operation->destination_parent_stat) != 0) {
    fprintf(stderr,
            "rename-no-replace: parent identity differs from authority\n");
    close_prepared(operation);
    return 4;
  }
  if (open_child_exact(operation->source_parent_fd, operation->source_name,
                       expected_source, require_directory,
                       &operation->source_fd, &operation->source_stat) != 0) {
    fprintf(stderr,
            "rename-no-replace: source identity differs from authority\n");
    close_prepared(operation);
    return 4;
  }
  if (operation->kind == OP_EXCHANGE_FILE) {
    if (open_child_exact(operation->destination_parent_fd,
                         operation->destination_name, expected_destination, 0,
                         &operation->destination_fd,
                         &operation->destination_stat) != 0) {
      fprintf(stderr,
              "rename-no-replace: exchange identity differs from authority\n");
      close_prepared(operation);
      return 4;
    }
  } else if (!named_child_absent(operation->destination_parent_fd,
                                 operation->destination_name)) {
    fprintf(stderr, "rename-no-replace: destination already exists\n");
    close_prepared(operation);
    return 3;
  }
  return 0;
}

static int
prepared_names_are_current(const struct prepared_operation *operation)
{
  int require_directory = operation->kind == OP_NO_REPLACE_DIRECTORY;
  if (!named_parent_as(operation->source_parent,
                       &operation->source_parent_stat) ||
      !named_parent_as(operation->destination_parent,
                       &operation->destination_parent_stat) ||
      !named_child_as(operation->source_parent_fd, operation->source_name,
                      &operation->source_stat, require_directory)) {
    return 0;
  }
  if (operation->kind == OP_EXCHANGE_FILE) {
    return named_child_as(operation->destination_parent_fd,
                          operation->destination_name,
                          &operation->destination_stat, 0);
  }
  return named_child_absent(operation->destination_parent_fd,
                            operation->destination_name);
}

static int
execute_prepared(struct prepared_operation *operation)
{
  int require_directory = operation->kind == OP_NO_REPLACE_DIRECTORY;
  if (!prepared_names_are_current(operation)) {
    fprintf(stderr,
            "rename-no-replace: prepared parent or operand identity changed\n");
    return 4;
  }

  if (operation->kind != OP_EXCHANGE_FILE) {
    if (rename_exclusive(operation->source_parent_fd, operation->source_name,
                         operation->destination_parent_fd,
                         operation->destination_name) != 0) {
      int error = errno;
      errno = error;
      perror("rename-no-replace");
      if (error == ENOSYS || error == EINVAL) {
        fprintf(stderr,
                "rename-no-replace: no supported no-replace rename syscall\n");
      }
      return error == EEXIST ? 3 : 1;
    }
    if (named_parent_as(operation->source_parent,
                        &operation->source_parent_stat) &&
        named_parent_as(operation->destination_parent,
                        &operation->destination_parent_stat) &&
        named_child_absent(operation->source_parent_fd,
                           operation->source_name) &&
        named_child_as(operation->destination_parent_fd,
                       operation->destination_name, &operation->source_stat,
                       require_directory)) {
      return 0;
    }
    fprintf(stderr,
            "rename-no-replace: parent or operand changed during rename; "
            "restoring\n");
    if (named_child_absent(operation->source_parent_fd,
                           operation->source_name) &&
        named_child_as(operation->destination_parent_fd,
                       operation->destination_name, &operation->source_stat,
                       require_directory) &&
        rename_exclusive(operation->destination_parent_fd,
                         operation->destination_name,
                         operation->source_parent_fd,
                         operation->source_name) != 0) {
      perror("rename-no-replace: exact-source restoration failed");
    }
    return 4;
  }

  if (rename_exchange(operation->source_parent_fd, operation->source_name,
                      operation->destination_parent_fd,
                      operation->destination_name) != 0) {
    int error = errno;
    errno = error;
    perror("rename-no-replace");
    if (error == ENOSYS || error == EINVAL) {
      fprintf(stderr,
              "rename-no-replace: no supported exchange rename syscall\n");
    }
    return 4;
  }
#ifdef RENAME_NO_REPLACE_TESTING
  if (test_after_exchange_barrier() != 0) {
    fprintf(stderr, "rename-no-replace: exchange test barrier failed\n");
    return 4;
  }
#endif
  if (named_parent_as(operation->source_parent,
                      &operation->source_parent_stat) &&
      named_parent_as(operation->destination_parent,
                      &operation->destination_parent_stat) &&
      named_child_as(operation->destination_parent_fd,
                     operation->destination_name, &operation->source_stat, 0) &&
      named_child_as(operation->source_parent_fd, operation->source_name,
                     &operation->destination_stat, 0)) {
    return 0;
  }
  fprintf(stderr,
          "rename-no-replace: parent or operand changed during exchange; "
          "restoring\n");
  if (named_child_as(operation->source_parent_fd, operation->source_name,
                     &operation->destination_stat, 0) &&
      named_child_as(operation->destination_parent_fd,
                     operation->destination_name, &operation->source_stat, 0)) {
    if (rename_exchange(operation->source_parent_fd, operation->source_name,
                        operation->destination_parent_fd,
                        operation->destination_name) != 0) {
      perror("rename-no-replace: exchange restoration failed");
    }
  }
  return 4;
}

static int
read_field(FILE *input, char **field)
{
  size_t length = 0;
  size_t capacity = 128;
  char *buffer = malloc(capacity);
  if (buffer == NULL) {
    return -1;
  }
  for (;;) {
    int byte = fgetc(input);
    if (byte == EOF) {
      free(buffer);
      return length == 0 ? 0 : -1;
    }
    if (byte == '\0') {
      buffer[length] = '\0';
      *field = buffer;
      return 1;
    }
    if (length + 1 >= capacity) {
      if (capacity >= 1024 * 1024) {
        free(buffer);
        return -1;
      }
      capacity *= 2;
      char *larger = realloc(buffer, capacity);
      if (larger == NULL) {
        free(buffer);
        return -1;
      }
      buffer = larger;
    }
    buffer[length++] = (char)byte;
  }
}

static int
run_broker(void)
{
  if (printf("READY\n") < 0 || fflush(stdout) != 0) {
    return 1;
  }
  for (;;) {
    char *field[7] = {NULL, NULL, NULL, NULL, NULL, NULL, NULL};
    int first = read_field(stdin, &field[0]);
    if (first == 0) {
      return 0;
    }
    if (first < 0) {
      return 1;
    }
    if (strcmp(field[0], "STOP") == 0) {
      free(field[0]);
      printf("STOPPED\n");
      fflush(stdout);
      return 0;
    }
    int valid = strcmp(field[0], "--no-replace-directory") == 0 ||
                strcmp(field[0], "--no-replace-file") == 0 ||
                strcmp(field[0], "--exchange-file") == 0;
    for (size_t index = 1; valid && index < 7; index++) {
      valid = read_field(stdin, &field[index]) == 1;
    }
    struct prepared_operation operation;
    int result = 4;
    if (valid) {
      result = prepare_operation(&operation, field[0], field[1], field[2],
                                 field[3], field[4], field[5], field[6]);
    }
    for (size_t index = 0; index < 7; index++) {
      free(field[index]);
    }
    if (!valid) {
      return 1;
    }
    if (result != 0) {
      printf("RESULT:%d\n", result);
      fflush(stdout);
      continue;
    }
    printf("ARMED\n");
    fflush(stdout);
    char *command = NULL;
    if (read_field(stdin, &command) != 1) {
      free(command);
      close_prepared(&operation);
      return 1;
    }
    if (strcmp(command, "CANCEL") == 0) {
      free(command);
      close_prepared(&operation);
      printf("CANCELED\n");
      fflush(stdout);
      continue;
    }
    if (strcmp(command, "GO") != 0) {
      free(command);
      close_prepared(&operation);
      return 1;
    }
    free(command);
    result = execute_prepared(&operation);
    close_prepared(&operation);
    printf("RESULT:%d\n", result);
    fflush(stdout);
  }
}

static void
usage(void)
{
  fprintf(stderr,
          "usage: rename-no-replace --no-replace-directory|--no-replace-file "
          "SOURCE DESTINATION EXPECTED_SOURCE_DEV:INO "
          "EXPECTED_SOURCE_PARENT_DEV:INO EXPECTED_DESTINATION_PARENT_DEV:INO\n"
          "       rename-no-replace --exchange-file SOURCE DESTINATION "
          "EXPECTED_SOURCE_DEV:INO EXPECTED_DESTINATION_DEV:INO "
          "EXPECTED_SOURCE_PARENT_DEV:INO EXPECTED_DESTINATION_PARENT_DEV:INO\n"
          "       rename-no-replace --broker\n");
}

int
main(int argc, char **argv)
{
  if (argc == 2 && strcmp(argv[1], "--broker") == 0) {
    return run_broker();
  }

  const char *expected_destination;
  if (argc == 7 &&
      (strcmp(argv[1], "--no-replace-directory") == 0 ||
       strcmp(argv[1], "--no-replace-file") == 0)) {
    expected_destination = "-";
  } else if (argc == 8 && strcmp(argv[1], "--exchange-file") == 0) {
    expected_destination = argv[5];
  } else {
    usage();
    return 2;
  }

  int parent_offset = argc == 7 ? 5 : 6;
  struct prepared_operation operation;
  int result = prepare_operation(&operation, argv[1], argv[2], argv[3], argv[4],
                                 expected_destination, argv[parent_offset],
                                 argv[parent_offset + 1]);
  if (result != 0) {
    return result;
  }
  result = execute_prepared(&operation);
  close_prepared(&operation);
  return result;
}
