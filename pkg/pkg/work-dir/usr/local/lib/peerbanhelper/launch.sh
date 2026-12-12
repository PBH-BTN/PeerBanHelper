#!/bin/sh
# Only an explicit restart request (42) should relaunch PBH.
export PBH_ABILITY_GRACEFULSHUTDOWN=${PBH_ABILITY_GRACEFULSHUTDOWN:-true}
export PBH_ABILITY_RESTART=${PBH_ABILITY_RESTART:-true}

while :; do
    "$@" &
    child=$!
    trap 'kill -TERM "$child" 2>/dev/null; wait "$child"; exit 0' TERM INT
    wait "$child"
    status=$?
    [ "$status" -eq 42 ] || exit "$status"
done
