#!/usr/bin/env bash
# Puts the test database image (Supabase Postgres) into the runner's Docker before the tests, so Testcontainers never
# pulls it (ci.yml). Usage: test-database-image.sh <image reference> <archive>.
# The archive is the image's cached copy (actions/cache). When it is there, the image is loaded from it. When it is not,
# or does not load, the image is pulled (ATTEMPTS tries, each stopped after PULL_SECONDS) and saved to the archive for
# the cache step. ECR Public limits anonymous pulls from GitHub's shared runners, so a registry problem fails here,
# naming the image, instead of inside the tests.
set -euo pipefail

if [[ $# -ne 2 || -z ${1:-} || -z ${2:-} ]]; then
  echo "::error::Usage: test-database-image.sh <image reference> <archive>"
  exit 64
fi
image=$1
archive=$2
attempts=${ATTEMPTS:-3}
pull_seconds=${PULL_SECONDS:-120}
pause_seconds=${PAUSE_SECONDS:-10}

# Runs a command and stops it after $1 seconds: returns the command's status, or 124 if it ran out of time. A watchdog,
# since the tests also run this script on macOS, whose bash 3.2 has neither `timeout` nor `wait -n`.
within() {
  local seconds=$1 running command watchdog status=0
  shift
  running="$(mktemp)" # the watchdog removes it when time runs out
  "$@" &
  command=$!
  (
    trap 'kill "$sleeper" 2> /dev/null; exit 0' TERM
    sleep "$seconds" &
    sleeper=$!
    wait "$sleeper" && rm -f "$running" && kill "$command"
  ) > /dev/null 2>&1 &
  watchdog=$!
  wait "$command" || status=$?
  kill "$watchdog" 2> /dev/null || true
  wait "$watchdog" 2> /dev/null || true
  if [[ -e $running ]]; then
    rm -f "$running"
    return "$status"
  fi
  return 124
}

if [[ -f $archive ]]; then
  if docker load --input "$archive" && docker image inspect "$image" > /dev/null; then
    echo "Loaded $image from the cache."
    exit 0
  fi
  echo "::warning::The cached copy of $image did not load; pulling the image instead."
  rm -f "$archive"
fi

for ((attempt = 1; attempt <= attempts; attempt++)); do
  status=0
  within "$pull_seconds" docker pull "$image" || status=$?
  if ((status == 0)); then
    if docker save --output "$archive" "$image"; then
      echo "Pulled $image and saved it for the cache."
    else
      rm -f "$archive"
      echo "::warning::Pulled $image but could not save it for the cache; the tests go on without it."
    fi
    exit 0
  fi
  if ((status == 124)); then
    problem="took longer than ${pull_seconds} s"
  else
    problem="failed"
  fi
  if ((attempt < attempts)); then
    pause=$((pause_seconds * attempt))
    echo "::warning::Pulling $image $problem (attempt $attempt of $attempts); trying again in $pause s."
    sleep "$pause"
  else
    echo "Pulling $image $problem (attempt $attempt of $attempts)."
  fi
done

echo "::error::Could not pull the test database image $image in $attempts attempts of at most $pull_seconds s each." \
  "The registry may be limiting pulls from this runner (ECR Public limits anonymous pulls from GitHub's shared" \
  "runners): re-run the job later. The tests did not run."
exit 1
