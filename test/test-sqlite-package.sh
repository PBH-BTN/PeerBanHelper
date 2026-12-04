#!/usr/bin/env bash
set -euo pipefail

platform=${1:?expected a target platform}
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
sh pkg/stage-libraries.sh "$platform" "$work/libraries"
cp build/libs/PeerBanHelper.jar "$work/"
cd "$work"

drivers=(libraries/sqlite-jdbc-*.jar)
classes=(libraries/sqlite-jdbc-*-without-natives.jar)
[[ ${#drivers[@]} == 2 && -f ${classes[0]} && -f ${classes[0]%-without-natives.jar}-natives-$platform.jar ]]

# Use the application's manifest class path, then reopen the database in a new JVM.
shell=(java --enable-native-access=ALL-UNNAMED -cp PeerBanHelper.jar org.h2.tools.Shell
       -driver org.sqlite.JDBC -url jdbc:sqlite:probe.db -user '' -password '')
"${shell[@]}" -sql "CREATE TABLE probe (value TEXT); INSERT INTO probe VALUES ('sqlite-package-ok');"
"${shell[@]}" -sql 'SELECT value FROM probe;' | tr -d '\r' | grep -Fx 'sqlite-package-ok'
