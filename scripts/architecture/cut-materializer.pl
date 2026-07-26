#!/usr/bin/env perl
use strict;
use warnings;
use bytes;

use Cwd qw(abs_path);
use Digest::SHA qw(sha256_hex);
use Fcntl qw(O_CREAT O_EXCL O_WRONLY);
use File::Basename qw(dirname);
use File::Path qw(make_path);
use File::Spec;
use File::Temp qw(tempdir);

sub fail {
  print STDERR "cut materializer: $_[0]\n";
  exit 1;
}

sub usage {
  print STDERR <<'EOF';
usage:
  cut-materializer.pl resolve --repository DIR --cut-sha SHA --owner OWNER
      --overlay REPOSITORY_PATH --output FILE
  cut-materializer.pl materialize --repository DIR --cut-sha SHA --owner OWNER
      --resolution FILE --staging DIR --evidence-staging DIR
EOF
  exit 2;
}

sub parse_options {
  my (@arguments) = @_;
  my %option;
  while (@arguments) {
    my $name = shift @arguments;
    usage() unless $name =~ /\A--([a-z][a-z0-9-]*)\z/ && @arguments;
    my $key = $1;
    fail("duplicate option --$key") if exists $option{$key};
    $option{$key} = shift @arguments;
  }
  return %option;
}

sub require_options {
  my ($option, @required) = @_;
  for my $name (@required) {
    fail("missing --$name") unless defined($option->{$name}) && $option->{$name} ne "";
  }
}

sub run_capture {
  my ($description, @command) = @_;
  open my $fh, "-|", @command or fail("$description: $!");
  binmode $fh, ":raw";
  local $/;
  my $bytes = <$fh>;
  close $fh or fail("$description failed");
  return defined($bytes) ? $bytes : "";
}

sub run_checked {
  my ($description, @command) = @_;
  system @command;
  fail("$description failed") unless $? == 0;
}

sub canonical_repository {
  my ($path) = @_;
  my $absolute = abs_path($path);
  fail("repository does not exist: $path") unless defined $absolute && -d $absolute;
  my $inside = run_capture("repository is not a Git worktree",
    "git", "-C", $absolute, "rev-parse", "--is-inside-work-tree");
  fail("repository is not a Git worktree") unless $inside eq "true\n";
  return $absolute;
}

sub validate_cut_sha {
  my ($repository, $sha) = @_;
  fail("CUT_SHA must be a full lowercase 40-hex commit")
    unless $sha =~ /\A[0-9a-f]{40}\z/;
  my $resolved = run_capture("cannot resolve CUT_SHA",
    "git", "-C", $repository, "rev-parse", "--verify", "$sha^{commit}");
  $resolved =~ s/\n\z//;
  fail("CUT_SHA does not identify the exact requested commit") unless $resolved eq $sha;
}

sub git_blob {
  my ($repository, $sha, $path) = @_;
  return run_capture("cannot read committed path " . encode_path($path),
    "git", "-C", $repository, "cat-file", "blob", "$sha:$path");
}

sub encode_path {
  my ($path) = @_;
  $path =~ s/%/%25/g;
  $path =~ s/([\x00-\x1F\x7F])/sprintf("%%%02X", ord($1))/ge;
  return $path;
}

sub decode_path {
  my ($encoded, $description) = @_;
  fail("empty $description") if $encoded eq "";
  fail("NUL byte in $description") if index($encoded, "\0") >= 0;
  my $invalid = $encoded;
  $invalid =~ s/%(?:25|09|0A|0D)//g;
  fail("invalid or non-canonical percent escape in $description")
    if index($invalid, "%") >= 0;
  $encoded =~ s/%(25|09|0A|0D)/chr(hex($1))/ge;
  return $encoded;
}

sub validate_destination {
  my ($path, $description) = @_;
  fail("absolute $description is forbidden: " . encode_path($path))
    if $path =~ m{\A/};
  fail("empty $description") if $path eq "";
  fail("trailing slash in $description: " . encode_path($path))
    if $path =~ m{/\z};
  fail("empty component in $description: " . encode_path($path))
    if index($path, "//") >= 0;
  my %forbidden = map { $_ => 1 } qw(
    .git .gradle build dist node_modules keys wallets raw captures snapshots
  );
  for my $component (split(m{/}, $path, -1)) {
    fail("non-canonical component in $description: " . encode_path($path))
      if $component eq "." || $component eq "..";
    fail("forbidden component '$component' in $description: " . encode_path($path))
      if $forbidden{lc($component)};
  }
}

sub parse_manifest {
  my ($bytes, $path) = @_;
  fail("$path contains CR or NUL bytes")
    if index($bytes, "\r") >= 0 || index($bytes, "\0") >= 0;
  my @line = split(/\n/, $bytes, -1);
  fail("$path lacks one final newline") unless pop(@line) eq "";
  my $header = shift @line;
  my $expected =
    "record\tdisposition\tmatch\tsource\tdestination\tauthority"
    . "\tresolver\tpredicate\tdeadline";
  fail("$path has malformed header") unless defined($header) && $header eq $expected;
  my @row;
  my $number = 1;
  for my $line (@line) {
    ++$number;
    fail("$path:$number contains a blank row") if $line eq "";
    my @field = split(/\t/, $line, -1);
    fail("$path:$number expected 9 fields") unless @field == 9;
    push @row, {
      record => $field[0],
      disposition => $field[1],
      match => $field[2],
      source => decode_path($field[3], "$path:$number source"),
      destination => $field[4] eq "-"
        ? "-"
        : decode_path($field[4], "$path:$number destination"),
      authority => $field[5],
      resolver => $field[6],
      predicate => $field[7],
      deadline => $field[8],
      line => $number,
    };
  }
  return \@row;
}

sub committed_manifest {
  my ($repository, $sha, $path) = @_;
  my $bytes = git_blob($repository, $sha, $path);
  return ($bytes, parse_manifest($bytes, $path));
}

sub conditionals {
  my ($rows) = @_;
  return grep {
    $_->{record} eq "classify" && $_->{disposition} eq "conditional"
  } @{$rows};
}

sub validate_committed_manifests {
  my ($repository, $sha) = @_;
  my ($universal_bytes, $universal) = committed_manifest(
    $repository, $sha, "config/architecture/kalxas-extraction.paths");
  my @unresolved = conditionals($universal);
  fail(scalar(@unresolved) . " unresolved conditional paths remain at CUT_SHA")
    if @unresolved;

  my $temporary = tempdir("bean-cut-check.XXXXXX", TMPDIR => 1, CLEANUP => 1);
  my $clone = "$temporary/source";
  run_checked("cannot create committed validation checkout",
    "git", "clone", "--quiet", "--shared", "--no-checkout", $repository, $clone);
  run_checked("cannot check out committed CUT_SHA",
    "git", "-C", $clone, "checkout", "--quiet", "--detach", $sha);
  my $checker = "$clone/scripts/check-three-owner-extraction-manifests.sh";
  fail("committed manifest checker is absent at CUT_SHA") unless -f $checker;
  run_checked("committed final manifest checker",
    "bash", $checker, "--require-final", $clone);
  return ($universal_bytes, $universal);
}

sub git_tree {
  my ($repository, $sha) = @_;
  my $bytes = run_capture("cannot enumerate committed CUT_SHA tree",
    "git", "-C", $repository, "ls-tree", "-r", "-z", "--full-tree", $sha);
  my %entry;
  for my $record (split(/\0/, $bytes, -1)) {
    next if $record eq "";
    my ($metadata, $path) = split(/\t/, $record, 2);
    fail("malformed git ls-tree record") unless defined $path;
    my ($mode, $type, $object) = split(/ /, $metadata, 3);
    fail("unsupported Git tree mode $mode for " . encode_path($path))
      unless $mode eq "100644" || $mode eq "100755" || $mode eq "120000";
    fail("unsupported Git tree type $type for " . encode_path($path))
      unless $type eq "blob";
    fail("duplicate Git tree path " . encode_path($path)) if exists $entry{$path};
    $entry{$path} = {
      mode => $mode,
      type => $type,
      object => $object,
      source => $path,
    };
  }
  return \%entry;
}

sub selected_rows {
  my ($repository, $sha, $owner, $universal) = @_;
  if ($owner eq "kalxas") {
    return [
      grep {
        $_->{record} eq "classify" && $_->{disposition} eq "kalxas-moved"
      } @{$universal}
    ];
  }
  my ($path, $disposition);
  if ($owner eq "bitgongjakso") {
    $path = "config/architecture/bitgongjakso-extraction.paths";
    $disposition = "bitgongjakso-moved";
  } elsif ($owner eq "zw3rk") {
    $path = "config/architecture/zw3rk-bean-retained.paths";
    $disposition = "zw3rk-retained";
  } else {
    fail("owner must be kalxas, bitgongjakso, or zw3rk");
  }
  my (undef, $rows) = committed_manifest($repository, $sha, $path);
  return [
    grep {
      $_->{record} eq "classify" && $_->{disposition} eq $disposition
    } @{$rows}
  ];
}

sub row_matches {
  my ($row, $path) = @_;
  return $path eq $row->{source} if $row->{match} eq "literal";
  fail("unsupported manifest match kind '$row->{match}'")
    unless $row->{match} eq "tree";
  return $path eq $row->{source}
    || index($path, "$row->{source}/") == 0;
}

sub row_destination {
  my ($row, $path) = @_;
  return $row->{destination} if $row->{match} eq "literal";
  my $suffix = substr($path, length($row->{source}));
  return $row->{destination} . $suffix;
}

sub add_resolution {
  my ($resolution, $destination, $entry, $origin) = @_;
  validate_destination($destination, "resolved destination");
  fail("duplicate resolved destination " . encode_path($destination))
    if exists $resolution->{$destination};
  my $casefold = lc($destination);
  for my $existing (keys %{$resolution}) {
    fail("case-fold-equivalent destination "
        . encode_path($existing) . " and " . encode_path($destination))
      if lc($existing) eq $casefold;
    fail("case-fold-equivalent destination hierarchy "
        . encode_path($existing) . " and " . encode_path($destination))
      if index(lc($existing), "$casefold/") == 0
        || index($casefold, lc($existing) . "/") == 0;
    fail("file destination is an ancestor of another destination: "
        . encode_path($existing) . " / " . encode_path($destination))
      if index($existing, "$destination/") == 0
        || index($destination, "$existing/") == 0;
  }
  $resolution->{$destination} = {
    %{$entry},
    destination => $destination,
    origin => $origin,
  };
}

sub resolve_entries {
  my ($repository, $sha, $owner, $overlay) = @_;
  my (undef, $universal) = validate_committed_manifests($repository, $sha);
  my $tree = git_tree($repository, $sha);
  my $rows = selected_rows($repository, $sha, $owner, $universal);
  my %resolution;
  my %selected_source;
  for my $row (@{$rows}) {
    fail("selected row has no destination at $row->{line}")
      if $row->{destination} eq "-";
    my @matches = sort grep { row_matches($row, $_) } keys %{$tree};
    fail("selected manifest row matches no committed path: "
        . encode_path($row->{source})) unless @matches;
    for my $source (@matches) {
      fail("overlapping selected rows for " . encode_path($source))
        if $selected_source{$source}++;
      add_resolution(\%resolution, row_destination($row, $source),
        $tree->{$source}, "owner");
    }
  }

  my @overlay = sort grep {
    $_ eq $overlay || index($_, "$overlay/") == 0
  } keys %{$tree};
  fail("committed overlay is absent at CUT_SHA: " . encode_path($overlay))
    unless @overlay;
  for my $source (@overlay) {
    my $destination = substr($source, length($overlay));
    $destination =~ s{\A/}{};
    fail("committed overlay contains no files: " . encode_path($overlay))
      if $destination eq "";
    add_resolution(\%resolution, $destination, $tree->{$source}, "overlay");
  }
  return \%resolution;
}

sub write_resolution {
  my ($path, $resolution) = @_;
  fail("resolver output already exists: $path") if -e $path || -l $path;
  my $parent = dirname($path);
  fail("resolver output parent does not exist: $parent") unless -d $parent;
  sysopen my $fh, $path, O_WRONLY | O_CREAT | O_EXCL, 0600
    or fail("cannot create resolver output $path: $!");
  binmode $fh, ":raw";
  print {$fh}
    "mode\ttype\tsource\tdestination\tobject\torigin\n";
  for my $destination (sort { $a cmp $b } keys %{$resolution}) {
    my $entry = $resolution->{$destination};
    print {$fh} join("\t",
      $entry->{mode},
      $entry->{type},
      encode_path($entry->{source}),
      encode_path($destination),
      $entry->{object},
      $entry->{origin}) . "\n";
  }
  close $fh or fail("cannot close resolver output $path: $!");
}

sub parse_resolution {
  my ($path) = @_;
  open my $fh, "<:raw", $path or fail("cannot read resolution $path: $!");
  my $header = <$fh>;
  fail("empty resolution $path") unless defined $header;
  chomp $header;
  fail("malformed resolution header")
    unless $header eq "mode\ttype\tsource\tdestination\tobject\torigin";
  my @row;
  my $previous;
  while (my $line = <$fh>) {
    chomp $line;
    my @field = split(/\t/, $line, -1);
    fail("malformed resolution row") unless @field == 6;
    my $source = decode_path($field[2], "resolution source");
    my $destination = decode_path($field[3], "resolution destination");
    fail("resolution is not sorted by destination")
      if defined($previous) && $destination lt $previous;
    $previous = $destination;
    push @row, {
      mode => $field[0],
      type => $field[1],
      source => $source,
      destination => $destination,
      object => $field[4],
      origin => $field[5],
    };
  }
  close $fh or fail("cannot close resolution $path: $!");
  fail("resolution contains no paths") unless @row;
  return \@row;
}

sub safe_symlink {
  my ($destination, $target) = @_;
  fail("unsafe symlink target for " . encode_path($destination))
    if $target eq "" || $target =~ m{\A/} || index($target, "\0") >= 0;
  my @part = split(m{/}, dirname($destination) . "/" . $target, -1);
  my @normalized;
  for my $part (@part) {
    next if $part eq "" || $part eq ".";
    if ($part eq "..") {
      fail("unsafe symlink target for " . encode_path($destination))
        unless @normalized;
      pop @normalized;
    } else {
      push @normalized, $part;
    }
  }
}

sub materialize {
  my ($repository, $sha, $owner, $resolution_path, $staging, $evidence) = @_;
  validate_cut_sha($repository, $sha);
  fail("staging directory is absent") unless -d $staging;
  fail("evidence staging directory is absent") unless -d $evidence;
  my $rows = parse_resolution($resolution_path);
  my @ledger;
  for my $row (@{$rows}) {
    my $path = "$staging/$row->{destination}";
    my $parent = dirname($path);
    make_path($parent, { mode => 0755 }) unless -d $parent;
    my $bytes = git_blob($repository, $sha, $row->{source});
    fail("unsupported resolved type $row->{type}") unless $row->{type} eq "blob";
    if ($row->{mode} eq "120000") {
      safe_symlink($row->{destination}, $bytes);
      symlink($bytes, $path)
        or fail("cannot create symlink " . encode_path($row->{destination}) . ": $!");
    } elsif ($row->{mode} eq "100644" || $row->{mode} eq "100755") {
      sysopen my $out, $path, O_WRONLY | O_CREAT | O_EXCL,
        $row->{mode} eq "100755" ? 0755 : 0644
        or fail("cannot create " . encode_path($row->{destination}) . ": $!");
      binmode $out, ":raw";
      print {$out} $bytes
        or fail("cannot write " . encode_path($row->{destination}) . ": $!");
      close $out
        or fail("cannot close " . encode_path($row->{destination}) . ": $!");
      chmod($row->{mode} eq "100755" ? 0755 : 0644, $path)
        or fail("cannot chmod " . encode_path($row->{destination}) . ": $!");
    } else {
      fail("unsupported resolved mode $row->{mode}");
    }
    push @ledger, join("\t",
      $row->{mode}, $row->{type}, encode_path($row->{destination}),
      sha256_hex($bytes), $row->{object}, $row->{origin});
  }
  chmod 0755, $staging or fail("cannot normalize staging root mode: $!");

  my $tree_bytes =
    "mode\ttype\tdestination\tsha256\tgit_object\torigin\n"
    . join("\n", @ledger) . "\n";
  my $resolution_bytes;
  {
    open my $fh, "<:raw", $resolution_path
      or fail("cannot reopen resolution $resolution_path: $!");
    local $/;
    $resolution_bytes = <$fh>;
    close $fh;
  }
  my $tree_hash = sha256_hex($tree_bytes);
  open my $tree_fh, ">:raw", "$evidence/tree.tsv"
    or fail("cannot write evidence tree: $!");
  print {$tree_fh} $tree_bytes;
  close $tree_fh or fail("cannot close evidence tree: $!");
  open my $tuple, ">:raw", "$evidence/tuple.properties"
    or fail("cannot write evidence tuple: $!");
  print {$tuple}
    "format=bean-cut-materialization-v1\n"
    . "cut_sha=$sha\n"
    . "owner=$owner\n"
    . "resolution_sha256=" . sha256_hex($resolution_bytes) . "\n"
    . "tree_sha256=$tree_hash\n";
  close $tuple or fail("cannot close evidence tuple: $!");
}

my $command = shift @ARGV // "";
usage() if $command eq "";
my %option = parse_options(@ARGV);

if ($command eq "resolve") {
  require_options(\%option, qw(repository cut-sha owner overlay output));
  my $repository = canonical_repository($option{repository});
  validate_cut_sha($repository, $option{"cut-sha"});
  validate_destination($option{overlay}, "overlay repository path");
  my $resolution = resolve_entries(
    $repository, $option{"cut-sha"}, $option{owner}, $option{overlay});
  write_resolution($option{output}, $resolution);
} elsif ($command eq "materialize") {
  require_options(\%option,
    qw(repository cut-sha owner resolution staging evidence-staging));
  my $repository = canonical_repository($option{repository});
  materialize($repository, $option{"cut-sha"}, $option{owner},
    $option{resolution}, $option{staging}, $option{"evidence-staging"});
} else {
  usage();
}
