#!/usr/bin/env bash
# Builds the reproducer and runs it four times, each with a watchdog:
#   1. the issue's plain Kotlin/Native snippet (no Compose),
#   2. the ui-test check: does runOnUiThread run its action directly on the main thread?
#   3. waitForIdle() with the real wall clock,
#   4. the same waitForIdle() test with the clockstep interposer (steps the wall clock back 5 us once).
# Exits 1 when the bug shows (2 and 4 fail on Compose Multiplatform 1.12.1), 0 when it does not.
# Run 1 copies ui-test's code instead of using it, so it fails with every version and is not counted.
#   ./run.sh                  build and run
#   SKIP_BUILD=1 ./run.sh     run the binaries already built
#   COMPOSE_VERSION=1.13.0-rc01 ./run.sh    another Compose Multiplatform version
#   CLOCKSTEP_US=20 FRAME_WORK_US=0 ./run.sh another clock step (default 5 us) or frame work (1000 us)
set -uo pipefail
cd "$(dirname "$0")"

if [[ -z "${SKIP_BUILD:-}" ]]; then
  ./gradlew --quiet ${COMPOSE_VERSION:+-PcomposeVersion=$COMPOSE_VERSION} \
    :snippet:linkDebugExecutableMacosArm64 :linkDebugTestMacosArm64 || exit 3
fi
mkdir -p build/clockstep
clang -dynamiclib -O2 -Wall clockstep/clockstep.c -o build/clockstep/libclockstep.dylib || exit 3

repro=snippet/build/bin/macosArm64/debugExecutable/repro.kexe
tests=build/bin/macosArm64/debugTest/test.kexe
clockstep=$PWD/build/clockstep/libclockstep.dylib
results=()

# run TITLE COMMAND...: runs COMMAND for at most 60 s (its own watchdogs act after 2 to 5 s), prints
# its output without the test runner's frame lines and stack traces, and records the result.
run() {
  local title=$1 out rc pid waited=0
  shift
  out=$(mktemp)
  echo
  echo "=== $title"
  echo "\$ ${*//$PWD\//}"
  "$@" >"$out" 2>&1 &
  pid=$!
  while kill -0 "$pid" 2>/dev/null && ((waited < 600)); do
    sleep 0.1
    waited=$((waited + 1))
  done
  if kill -0 "$pid" 2>/dev/null; then
    kill -KILL "$pid"
    wait "$pid" 2>/dev/null
    rc=124
    echo "run.sh: still running after 60 s; killed it" >>"$out"
  else
    wait "$pid"
    rc=$?
  fi
  grep -v -E '^[[:space:]]+at |^\[(==========|----------)\]' "$out"
  rm -f "$out"
  if ((rc == 0)); then results+=("PASS     $title"); else results+=("FAIL ($rc) $title"); fi
}

run "1. Plain Kotlin/Native, no Compose: the issue's snippet" \
  "$repro"
run "2. ui-test: runOnUiThread on the main thread" \
  "$tests" --ktest_filter='RunLoopHangTest.runOnUiThread*'
run "3. ui-test: waitForIdle() with the real wall clock" \
  "$tests" --ktest_filter='RunLoopHangTest.waitForIdle*'
run "4. ui-test: waitForIdle() when the wall clock steps back ${CLOCKSTEP_US:-5} us once" \
  env DYLD_INSERT_LIBRARIES="$clockstep" "$tests" --ktest_filter='RunLoopHangTest.waitForIdle*'

echo
echo "=== Summary"
printf '%s\n' "${results[@]}"
# The verdict comes from the ui-test runs 2 to 4 only (see the top).
if [[ "${results[*]:1}" == *FAIL* ]]; then
  echo "The bug shows."
  exit 1
fi
echo "The bug does not show in ui-test (run 1 copies the old code, so it fails with every version)."
