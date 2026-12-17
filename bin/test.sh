#!/bin/bash

function bloop_version {
  grep "val bloop =" project/V.scala | sed -n 's/.*"\(.*\)".*/\1/p'
}

function run_with_restart_loop {
  local max_attempts=5
  local timeout_seconds=20
  local attempt=1

  while [ $attempt -le $max_attempts ]; do
    echo "Attempt $attempt/$max_attempts: Running bloop command..."

    # Run the command with timeout
    timeout $timeout_seconds "$COURSIER" launch -M bloop.cli.Bloop -r https://central.sonatype.com/repository/maven-snapshots/ ch.epfl.scala:bloop-cli_2.13:$(bloop_version) -- about
    local exit_code=$?

    if [ $exit_code -eq 0 ]; then
      echo "Bloop command completed successfully"
      return 0
    elif [ $exit_code -eq 124 ]; then
      echo "Bloop command timed out after ${timeout_seconds} seconds (attempt $attempt/$max_attempts)"
      # Kill any remaining coursier/bloop processes
      pkill -f "coursier.*bloop" || true
      pkill -f "bloop" || true
      sleep $((attempt * 10))
    else
      echo "Bloop command failed with exit code $exit_code (attempt $attempt/$max_attempts)"
      # Back off, so that we don't keep hitting Maven Central when rate limited (HTTP 429)
      sleep $((attempt * 10))
    fi

    attempt=$((attempt + 1))
  done

  echo "All $max_attempts attempts failed. Continuing with script..."
  return 1
}

if [ -n "$CI" ]; then
  # Google's mirror of Maven Central comes first, so that many jobs starting at
  # once don't get rate limited (HTTP 429) by Maven Central
  export COURSIER_REPOSITORIES="https://maven-central.storage-download.googleapis.com/maven2/|central|ivy2local|https://central.sonatype.com/repository/maven-snapshots/"
else
  export COURSIER_REPOSITORIES="central|ivy2local|https://central.sonatype.com/repository/maven-snapshots/"
fi
export BLOOP_JAVA_OPTS="-Xss4m -Xmx2G -XX:MaxInlineLevel=20 -XX:+UseZGC -XX:ZUncommitDelay=30 -XX:ZCollectionInterval=5 -XX:+IgnoreUnrecognizedVMOptions -Dbloop.ignore-sig-int=true"

mkdir -p ~/.bloop
# Prefer the native launcher installed by coursier/setup-action. The JVM based
# `coursier` launcher downloads its own jars (coursier-cli, scala3-library, ...)
# from Maven Central on every new coursier release, which are often not in the
# CI cache and get rate limited (HTTP 429) when many jobs start at once.
if command -v cs >/dev/null 2>&1; then
  COURSIER=cs
else
  curl -fsSL --retry 5 --retry-all-errors --retry-delay 5 -o coursier https://github.com/coursier/coursier/releases/latest/download/coursier && chmod +x coursier
  COURSIER=./coursier
fi
run_with_restart_loop

cat ~/.local/share/scalacli/bloop/daemon/output

echo $PWD
sbt "$1"

# sbt must be the last command - its exit code signals if tests passed or not
