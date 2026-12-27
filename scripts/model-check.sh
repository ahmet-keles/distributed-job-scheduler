#!/usr/bin/env bash
# Checks the lease design in specs/. The clock problem is expected until it is fixed.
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
java -cp "$jar" tlc2.TLC -config SameClocks.cfg JobLease.tla > same.log 2>&1 || { cat same.log; exit 1; }
echo "Clocks agree:  no problem in any order of events."
if java -cp "$jar" tlc2.TLC -config SkewedClocks.cfg JobLease.tla > skewed.log 2>&1; then
  echo "Clocks differ: no problem either. The clock bug is fixed in the design."
elif grep -q "Invariant LiveLeaseIsSafe is violated" skewed.log; then
  echo "Clocks differ: a healthy worker can lose its job (known problem, see specs/README.md)."
else
  cat skewed.log; exit 1
fi
