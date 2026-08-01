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
use JSON::PP qw(decode_json);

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
  cut-materializer.pl history-map --repository DIR --cut-sha SHA --owner OWNER
      (--output FILE | --check REPOSITORY_PATH)
  cut-materializer.pl filter-spec --repository DIR --cut-sha SHA --map REPOSITORY_PATH
      --output FILE
  cut-materializer.pl apply-overlay --repository DIR --cut-sha SHA
      --resolution FILE --staging DIR
  cut-materializer.pl git-tree-ledger --repository DIR --commit COMMIT --output FILE
  cut-materializer.pl verify-gitleaks-baseline --staging DIR
  cut-materializer.pl verify-gitleaks-history-baseline --staging DIR --report FILE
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
  my %forbidden_anywhere = map { $_ => 1 } qw(
    .git .gradle node_modules
  );
  my %forbidden_at_root = map { $_ => 1 } qw(
    build dist keys wallets raw captures snapshots
  );
  my @component = split(m{/}, $path, -1);
  for my $index (0 .. $#component) {
    my $component = $component[$index];
    fail("non-canonical component in $description: " . encode_path($path))
      if $component eq "." || $component eq "..";
    fail("forbidden component '$component' in $description: " . encode_path($path))
      if $forbidden_anywhere{lc($component)};
    fail("forbidden root component '$component' in $description: " . encode_path($path))
      if $index == 0 && $forbidden_at_root{lc($component)};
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
  my $committed_checker = "$clone/scripts/check-three-owner-extraction-manifests.sh";
  fail("committed manifest checker is absent at CUT_SHA")
    unless -f $committed_checker;
  my $checker = $0 =~ m{\A/dev/fd/[0-9]+\z}
      && defined($ENV{BEAN_SPLIT_TOOL_CHECK_EXTRACTION_MANIFESTS})
    ? $ENV{BEAN_SPLIT_TOOL_CHECK_EXTRACTION_MANIFESTS}
    : $committed_checker;
  fail("bound manifest checker is absent") unless -f $checker;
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

sub read_strict_lines {
  my ($path, $description) = @_;
  fail("$description is absent") unless -f $path && !-l $path;
  open my $fh, "<:raw", $path or fail("cannot read $description: $!");
  local $/;
  my $bytes = <$fh>;
  close $fh or fail("cannot close $description: $!");
  fail("$description contains CR or NUL bytes")
    if index($bytes, "\r") >= 0 || index($bytes, "\0") >= 0;
  my @line = split(/\n/, $bytes, -1);
  fail("$description lacks one final newline") unless pop(@line) eq "";
  fail("$description contains a blank row") if grep { $_ eq "" } @line;
  return @line;
}

sub verify_gitleaks_baseline {
  my ($staging) = @_;
  fail("staging directory is absent") unless -d $staging;
  my @ignore = read_strict_lines(
    "$staging/.gitleaksignore", "gitleaks fingerprint baseline");
  my @ledger = read_strict_lines(
    "$staging/.gitleaksignore.sha256", "gitleaks fingerprint digest ledger");
  fail("malformed gitleaks fingerprint digest ledger header")
    unless shift(@ledger) eq "fingerprint\tsha256";

  my (%ignore, %ledger, %digest);
  my $previous;
  for my $fingerprint (@ignore) {
    fail("gitleaks fingerprint baseline is not sorted")
      if defined($previous) && $fingerprint lt $previous;
    $previous = $fingerprint;
    fail("duplicate gitleaks fingerprint: $fingerprint")
      if $ignore{$fingerprint}++;
    fail("malformed gitleaks fingerprint: $fingerprint")
      unless $fingerprint =~ /\A(.+):([a-z0-9-]+):([1-9][0-9]*)\z/;
    validate_destination($1, "gitleaks fingerprint path");
  }

  $previous = undef;
  for my $row (@ledger) {
    my @field = split(/\t/, $row, -1);
    fail("malformed gitleaks fingerprint digest row")
      unless @field == 2
      && defined($field[1])
      && $field[0] ne ""
      && $field[1] =~ /\A[0-9a-f]{64}\z/;
    my ($fingerprint, $sha) = @field;
    fail("malformed gitleaks fingerprint digest row")
      unless defined($sha)
      && $fingerprint ne ""
      && $sha =~ /\A[0-9a-f]{64}\z/;
    fail("gitleaks fingerprint digest ledger is not sorted")
      if defined($previous) && $fingerprint lt $previous;
    $previous = $fingerprint;
    fail("duplicate gitleaks fingerprint digest: $fingerprint")
      if exists $ledger{$fingerprint};
    $ledger{$fingerprint} = $sha;
  }

  for my $fingerprint (keys %ignore) {
    fail("gitleaks fingerprint lacks a digest: $fingerprint")
      unless exists $ledger{$fingerprint};
  }
  for my $fingerprint (keys %ledger) {
    fail("gitleaks digest has no fingerprint: $fingerprint")
      unless exists $ignore{$fingerprint};
    $fingerprint =~ /\A(.+):[a-z0-9-]+:[1-9][0-9]*\z/
      or fail("malformed gitleaks fingerprint digest: $fingerprint");
    my $relative = $1;
    my $path = "$staging/$relative";
    fail("gitleaks baseline source is absent: " . encode_path($relative))
      unless -f $path && !-l $path;
    if (!exists $digest{$relative}) {
      open my $fh, "<:raw", $path
        or fail("cannot read gitleaks baseline source: $!");
      local $/;
      my $bytes = <$fh>;
      close $fh or fail("cannot close gitleaks baseline source: $!");
      $digest{$relative} = sha256_hex($bytes);
    }
    fail("gitleaks baseline source digest changed: " . encode_path($relative))
      unless $digest{$relative} eq $ledger{$fingerprint};
  }
  return \%ledger;
}

sub read_raw_file {
  my ($path, $description) = @_;
  fail("$description is absent") unless -f $path && !-l $path;
  open my $fh, "<:raw", $path or fail("cannot read $description: $!");
  local $/;
  my $bytes = <$fh>;
  close $fh or fail("cannot close $description: $!");
  return defined($bytes) ? $bytes : "";
}

sub historical_gitleaks_identity {
  my ($staging, $fingerprint) = @_;
  fail("malformed historical Gitleaks fingerprint: $fingerprint")
    unless $fingerprint
      =~ /\A([0-9a-f]{40}):(.+):([a-z0-9-]+):([1-9][0-9]*)\z/;
  my ($commit, $path, $rule, $line) = ($1, $2, $3, $4);
  validate_destination($path, "historical Gitleaks path");

  my $resolved = run_capture("cannot resolve historical Gitleaks commit",
    "git", "-C", $staging, "rev-parse", "--verify", "$commit^{commit}");
  $resolved =~ s/\n\z//;
  fail("historical Gitleaks commit is not exact: $commit")
    unless $resolved eq $commit;
  system("git", "-C", $staging, "merge-base", "--is-ancestor", $commit, "HEAD");
  fail("historical Gitleaks commit is not reachable from HEAD: $commit")
    unless $? == 0;

  my $blob = run_capture("cannot resolve historical Gitleaks blob",
    "git", "-C", $staging, "rev-parse", "--verify", "$commit:$path");
  $blob =~ s/\n\z//;
  fail("historical Gitleaks path is not a blob: " . encode_path($path))
    unless $blob =~ /\A[0-9a-f]{40}\z/;
  my $type = run_capture("cannot inspect historical Gitleaks blob",
    "git", "-C", $staging, "cat-file", "-t", $blob);
  fail("historical Gitleaks path is not a blob: " . encode_path($path))
    unless $type eq "blob\n";
  my $sha = sha256_hex(git_blob($staging, $commit, $path));
  return {
    fingerprint => $fingerprint,
    current_fingerprint => "$path:$rule:$line",
    blob => $blob,
    sha256 => $sha,
  };
}

sub verify_gitleaks_history_baseline {
  my ($staging, $report_path) = @_;
  fail("staging directory is absent") unless -d $staging;
  my $current = verify_gitleaks_baseline($staging);
  my @ledger = read_strict_lines(
    "$staging/.gitleaks-history.sha256",
    "historical Gitleaks fingerprint digest ledger");
  fail("malformed historical Gitleaks ledger header")
    unless shift(@ledger) eq "fingerprint\tblob\tsha256";

  my (%ledger, $previous);
  for my $row (@ledger) {
    my @field = split(/\t/, $row, -1);
    fail("malformed historical Gitleaks ledger row")
      unless @field == 3
      && $field[0]
        =~ /\A[0-9a-f]{40}:.+:[a-z0-9-]+:[1-9][0-9]*\z/
      && $field[1] =~ /\A[0-9a-f]{40}\z/
      && $field[2] =~ /\A[0-9a-f]{64}\z/;
    fail("historical Gitleaks ledger is not sorted")
      if defined($previous) && $field[0] lt $previous;
    $previous = $field[0];
    fail("duplicate historical Gitleaks fingerprint: $field[0]")
      if exists $ledger{$field[0]};
    $ledger{$field[0]} = { blob => $field[1], sha256 => $field[2] };
  }

  my $report_bytes = read_raw_file($report_path, "redacted Gitleaks history report");
  my $report;
  eval { $report = decode_json($report_bytes); 1 }
    or fail("redacted Gitleaks history report is malformed JSON");
  fail("redacted Gitleaks history report is not an array")
    unless ref($report) eq "ARRAY";

  my (%finding, %used);
  for my $entry (@{$report}) {
    fail("redacted Gitleaks history finding is not an object")
      unless ref($entry) eq "HASH";
    my $fingerprint = $entry->{Fingerprint};
    fail("redacted Gitleaks history finding lacks an exact fingerprint")
      unless defined($fingerprint) && !ref($fingerprint)
      && $fingerprint
        =~ /\A[0-9a-f]{40}:.+:[a-z0-9-]+:[1-9][0-9]*\z/;
    for my $field (qw(Commit File RuleID StartLine)) {
      fail("historical Gitleaks finding lacks required scalar fields")
        unless defined($entry->{$field}) && !ref($entry->{$field});
    }
    my $reported_fingerprint = join(":",
      $entry->{Commit}, $entry->{File}, $entry->{RuleID}, $entry->{StartLine});
    fail("historical Gitleaks fingerprint fields do not match report")
      unless $reported_fingerprint eq $fingerprint;
    $finding{$fingerprint} = 1;
  }

  my (@unreviewed, @changed);
  for my $fingerprint (sort keys %finding) {
    my $identity = historical_gitleaks_identity($staging, $fingerprint);
    if (exists $ledger{$fingerprint}) {
      my $expected = $ledger{$fingerprint};
      fail("historical Gitleaks blob identity mismatch: $fingerprint")
        unless $identity->{blob} eq $expected->{blob};
      fail("historical Gitleaks blob digest mismatch: $fingerprint")
        unless $identity->{sha256} eq $expected->{sha256};
      $used{$fingerprint} = 1;
      next;
    }
    if (exists $current->{$identity->{current_fingerprint}}) {
      if ($current->{$identity->{current_fingerprint}} eq $identity->{sha256}) {
        next;
      }
      push @changed, join("\t", $fingerprint,
        $identity->{blob}, $identity->{sha256});
      next;
    }
    push @unreviewed, join("\t", $fingerprint,
      $identity->{blob}, $identity->{sha256});
  }
  if (@changed || @unreviewed) {
    my $description = @changed
      ? "historical Gitleaks finding differs from reviewed current bytes"
      : "unreviewed historical Gitleaks findings";
    fail("$description; exact candidate rows:\n"
      . join("\n", @changed, @unreviewed));
  }
  for my $fingerprint (sort keys %ledger) {
    fail("historical Gitleaks ledger row has no finding: $fingerprint")
      unless $used{$fingerprint};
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

sub current_owner_entries {
  my ($repository, $sha, $owner) = @_;
  my (undef, $universal) = committed_manifest(
    $repository, $sha, "config/architecture/kalxas-extraction.paths");
  my $tree = git_tree($repository, $sha);
  my $rows = selected_rows($repository, $sha, $owner, $universal);
  my %entry;
  for my $row (@{$rows}) {
    fail("selected row has no destination at $row->{line}")
      if $row->{destination} eq "-";
    validate_destination($row->{destination}, "history-map destination");
    my @matches = sort grep { row_matches($row, $_) } keys %{$tree};
    fail("selected history-map row matches no committed path: "
        . encode_path($row->{source})) unless @matches;
    for my $source (@matches) {
      my $destination = row_destination($row, $source);
      validate_destination($destination, "history-map resolved destination");
      fail("current source is selected more than once: " . encode_path($source))
        if exists $entry{$source};
      $entry{$source} = {
        destination => $destination,
        row => $row,
      };
    }
  }
  return ($rows, \%entry);
}

sub rename_predecessors {
  my ($repository, $sha) = @_;
  my $bytes = run_capture("cannot enumerate historical renames",
    "git", "-C", $repository, "log", "--format=format:", "--name-status",
    "-z", "-M", "--diff-filter=R", $sha, "--");
  my @field = split(/\0/, $bytes, -1);
  @field = grep { $_ ne "" } @field;
  my %previous;
  while (@field) {
    my $status = shift @field;
    fail("malformed historical rename status")
      unless defined($status) && $status =~ /\AR[0-9]{1,3}\z/ && @field >= 2;
    my $old = shift @field;
    my $new = shift @field;
    push @{$previous{$new}}, $old;
  }
  return \%previous;
}

sub history_map_bytes {
  my ($repository, $sha, $owner) = @_;
  my ($rows, $current) = current_owner_entries($repository, $sha, $owner);
  my $previous = rename_predecessors($repository, $sha);
  my %line;
  for my $row (@{$rows}) {
    my $current_line = join("\t",
      "current",
      $row->{match},
      encode_path($row->{source}),
      encode_path($row->{destination}),
      encode_path($row->{source}),
      "manifest");
    $line{$current_line} = 1;
  }

  my %historical_destination;
  for my $source (sort keys %{$current}) {
    my @queue = @{$previous->{$source} // []};
    my %seen;
    while (@queue) {
      my $historical = shift @queue;
      next if $seen{$historical}++;
      my $destination = $current->{$source}->{destination};
      if (exists $historical_destination{$historical}
          && $historical_destination{$historical} ne $destination) {
        fail("historical source maps to multiple destinations: "
          . encode_path($historical));
      }
      $historical_destination{$historical} = $destination;
      push @queue, @{$previous->{$historical} // []};
      next if exists $current->{$historical}
        && $current->{$historical}->{destination} eq $destination;
      my $history_line = join("\t",
        "history",
        "literal",
        encode_path($historical),
        encode_path($destination),
        encode_path($source),
        "rename-detected");
      $line{$history_line} = 1;
    }
  }
  return
    "record\tmatch\tsource\tdestination\tcurrent_source\tprovenance\n"
    . join("\n", sort { $a cmp $b } keys %line) . "\n";
}

sub atomic_write {
  my ($path, $bytes) = @_;
  fail("output parent does not exist: " . dirname($path)) unless -d dirname($path);
  my $temporary = "$path.tmp.$$";
  fail("temporary output already exists: $temporary") if -e $temporary || -l $temporary;
  sysopen my $fh, $temporary, O_WRONLY | O_CREAT | O_EXCL, 0600
    or fail("cannot create $temporary: $!");
  binmode $fh, ":raw";
  print {$fh} $bytes or fail("cannot write $temporary: $!");
  close $fh or fail("cannot close $temporary: $!");
  rename($temporary, $path) or fail("cannot replace $path: $!");
}

sub repository_relative_path {
  my ($repository, $path) = @_;
  my $relative = $path;
  if (File::Spec->file_name_is_absolute($path)) {
    my $absolute = abs_path($path);
    fail("checked path is absent: $path") unless defined $absolute;
    fail("checked path is outside the source repository")
      unless index("$absolute/", "$repository/") == 0;
    $relative = substr($absolute, length($repository) + 1);
  }
  validate_destination($relative, "checked repository path");
  return $relative;
}

sub parse_history_map {
  my ($bytes, $description) = @_;
  fail("$description contains CR or NUL bytes")
    if index($bytes, "\r") >= 0 || index($bytes, "\0") >= 0;
  my @line = split(/\n/, $bytes, -1);
  fail("$description lacks one final newline") unless pop(@line) eq "";
  my $header = shift @line;
  fail("$description has malformed header")
    unless defined($header)
      && $header eq
        "record\tmatch\tsource\tdestination\tcurrent_source\tprovenance";
  my @row;
  my $previous;
  for my $line (@line) {
    fail("$description contains blank row") if $line eq "";
    fail("$description is not byte-sorted")
      if defined($previous) && $line lt $previous;
    $previous = $line;
    my @field = split(/\t/, $line, -1);
    fail("$description row expected 6 fields") unless @field == 6;
    fail("$description has invalid record '$field[0]'")
      unless $field[0] eq "current" || $field[0] eq "history";
    fail("$description has invalid match '$field[1]'")
      unless $field[1] eq "literal" || $field[1] eq "tree";
    my $source = decode_path($field[2], "$description source");
    my $destination = decode_path($field[3], "$description destination");
    my $current = decode_path($field[4], "$description current source");
    validate_destination($source, "history source");
    validate_destination($destination, "history destination");
    validate_destination($current, "history current source");
    push @row, {
      record => $field[0],
      match => $field[1],
      source => $source,
      destination => $destination,
      current_source => $current,
      provenance => $field[5],
    };
  }
  fail("$description contains no rows") unless @row;
  return \@row;
}

sub history_filter_spec {
  my ($bytes, $description) = @_;
  my $rows = parse_history_map($bytes, $description);
  my (%selection, %rename);
  for my $row (@{$rows}) {
    my ($source, $destination) = ($row->{source}, $row->{destination});
    fail("$description cannot represent newline paths in git-filter-repo")
      if $source =~ /[\r\n]/ || $destination =~ /[\r\n]/;
    fail("$description contains ambiguous filter delimiter")
      if index($source, "==>") >= 0 || index($destination, "==>") >= 0;
    if ($row->{match} eq "tree") {
      $source .= "/";
      $destination .= "/";
    }
    $selection{"literal:$source"} = 1;
    $rename{"literal:$source==>$destination"} = 1
      if $source ne $destination;
  }
  return join("\n", sort(keys %selection), sort(keys %rename)) . "\n";
}

sub apply_overlay {
  my ($repository, $sha, $resolution_path, $staging) = @_;
  fail("history staging is not a Git worktree") unless -d "$staging/.git";
  my $rows = parse_resolution($resolution_path);
  my @overlay = grep { $_->{origin} eq "overlay" } @{$rows};
  fail("resolution contains no overlay rows") unless @overlay;
  for my $row (@overlay) {
    my $path = "$staging/$row->{destination}";
    fail("overlay would overwrite filtered source: " . encode_path($row->{destination}))
      if -e $path || -l $path;
    my $parent = dirname($path);
    make_path($parent, { mode => 0755 }) unless -d $parent;
    my $bytes = git_blob($repository, $sha, $row->{source});
    if ($row->{mode} eq "120000") {
      safe_symlink($row->{destination}, $bytes);
      symlink($bytes, $path)
        or fail("cannot create overlay symlink " . encode_path($row->{destination}) . ": $!");
    } elsif ($row->{mode} eq "100644" || $row->{mode} eq "100755") {
      sysopen my $out, $path, O_WRONLY | O_CREAT | O_EXCL,
        $row->{mode} eq "100755" ? 0755 : 0644
        or fail("cannot create overlay " . encode_path($row->{destination}) . ": $!");
      binmode $out, ":raw";
      print {$out} $bytes
        or fail("cannot write overlay " . encode_path($row->{destination}) . ": $!");
      close $out
        or fail("cannot close overlay " . encode_path($row->{destination}) . ": $!");
      chmod($row->{mode} eq "100755" ? 0755 : 0644, $path)
        or fail("cannot chmod overlay " . encode_path($row->{destination}) . ": $!");
    } else {
      fail("unsupported overlay mode $row->{mode}");
    }
    {
      local $ENV{GIT_LITERAL_PATHSPECS} = 1;
      run_checked(
        "cannot stage overlay " . encode_path($row->{destination}),
        "git", "-C", $staging, "add", "--force", "--", $row->{destination});
    }
  }
}

sub git_tree_ledger {
  my ($repository, $commit) = @_;
  my $resolved = run_capture("cannot resolve filtered commit",
    "git", "-C", $repository, "rev-parse", "--verify", "$commit^{commit}");
  $resolved =~ s/\n\z//;
  my $tree = git_tree($repository, $resolved);
  my @line;
  for my $path (sort keys %{$tree}) {
    my $bytes = git_blob($repository, $resolved, $path);
    push @line, join("\t",
      $tree->{$path}->{mode}, $tree->{$path}->{type}, encode_path($path),
      sha256_hex($bytes), $tree->{$path}->{object});
  }
  return "mode\ttype\tpath\tsha256\tgit_object\n" . join("\n", @line) . "\n";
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
} elsif ($command eq "history-map") {
  require_options(\%option, qw(repository cut-sha owner));
  fail("history-map requires exactly one of --output or --check")
    unless (exists($option{output}) xor exists($option{check}));
  my $repository = canonical_repository($option{repository});
  validate_cut_sha($repository, $option{"cut-sha"});
  my $expected = history_map_bytes(
    $repository, $option{"cut-sha"}, $option{owner});
  if (exists $option{output}) {
    fail("history-map output already exists: $option{output}")
      if -e $option{output} || -l $option{output};
    atomic_write($option{output}, $expected);
  } else {
    my $relative = repository_relative_path($repository, $option{check});
    my $actual = git_blob($repository, $option{"cut-sha"}, $relative);
    fail("history path map is stale at CUT_SHA: " . encode_path($relative))
      unless $actual eq $expected;
  }
} elsif ($command eq "filter-spec") {
  require_options(\%option, qw(repository cut-sha map output));
  my $repository = canonical_repository($option{repository});
  validate_cut_sha($repository, $option{"cut-sha"});
  my $relative = repository_relative_path($repository, $option{map});
  my $bytes = git_blob($repository, $option{"cut-sha"}, $relative);
  fail("filter-spec output already exists: $option{output}")
    if -e $option{output} || -l $option{output};
  atomic_write($option{output}, history_filter_spec($bytes, $relative));
} elsif ($command eq "apply-overlay") {
  require_options(\%option, qw(repository cut-sha resolution staging));
  my $repository = canonical_repository($option{repository});
  validate_cut_sha($repository, $option{"cut-sha"});
  apply_overlay($repository, $option{"cut-sha"}, $option{resolution},
    $option{staging});
} elsif ($command eq "git-tree-ledger") {
  require_options(\%option, qw(repository commit output));
  my $repository = canonical_repository($option{repository});
  fail("tree-ledger output already exists: $option{output}")
    if -e $option{output} || -l $option{output};
  atomic_write($option{output},
    git_tree_ledger($repository, $option{commit}));
} elsif ($command eq "verify-gitleaks-baseline") {
  require_options(\%option, qw(staging));
  verify_gitleaks_baseline($option{staging});
} elsif ($command eq "verify-gitleaks-history-baseline") {
  require_options(\%option, qw(staging report));
  verify_gitleaks_history_baseline($option{staging}, $option{report});
} else {
  usage();
}
