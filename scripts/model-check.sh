#!/usr/bin/env bash
# Checks the lease design in specs/, and that the model still catches the old clock problem.
set -euo pipefail
cd "$(dirname "$0")/.."
jar="${XDG_CACHE_HOME:-$HOME/.cache}/tla2tools-1.7.4.jar"
sum=936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88
if [ ! -f "$jar" ]; then
  mkdir -p "$(dirname "$jar")"
  curl -fsSL -o "$jar" https://github.com/tlaplus/tlaplus/releases/download/v1.7.4/tla2tools.jar
fi
echo "$sum  $jar" | shasum -a 256 -c - >/dev/null
work=$(mktemp -d); trap 'rm -rf "$work"' EXIT
cp specs/JobLease.tla specs/*.cfg "$work"; cd "$work"
java -cp "$jar" tlc2.TLC -config DatabaseClock.cfg JobLease.tla > database.log 2>&1 || { cat database.log; exit 1; }
echo "Database clock: no problem in any order of events, even when server clocks differ."
if java -cp "$jar" tlc2.TLC -config ServerClocks.cfg JobLease.tla > server.log 2>&1; then
  echo "Server clocks: the model no longer finds the old problem, so it may not be checking anything." >&2
  exit 1
elif grep -q "Invariant LiveLeaseIsSafe is violated" server.log; then
  echo "Server clocks (old design): a healthy worker can lose its job, as expected."
else
  cat server.log; exit 1
fi
