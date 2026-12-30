#!/bin/bash
# build-sim.sh FIRMWARE_DIR OUT: the firmware (native build with -DSIM) with forge_sim.c around it
set -e
here=$(cd "$(dirname "$0")" && pwd); out=$2; o=$(mktemp -d); t=$o/sim-test-V40-96ELN
cd "$1/tests/native"
c=$(make -n "$t" O="$o" | grep -- '-lm$')
c=${c//..\/..\/tools\/sim\/sim_test.c/$here/forge_sim.c}; c=${c//-Werror/}; c=${c//$t/$out}
eval "$c"
