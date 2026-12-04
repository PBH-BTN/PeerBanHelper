#!/bin/sh
# Assemble the flat libraries directory used by java -jar.
set -eu

platform=${1:?expected a target platform or universal}
destination=${2:?expected a destination directory}
source_dir=build/distribution-libs

set -- "$source_dir"/common/sqlite-jdbc-*-without-natives.jar
if [ "$#" -ne 1 ] || [ ! -f "$1" ]; then
    echo "Expected one SQLite Java driver in $source_dir/common" >&2
    exit 1
fi
driver=${1##*/}
prefix=${driver%-without-natives.jar}

if [ "$platform" = universal ]; then
    set -- windows mac linux freebsd android
else
    set -- "$platform"
fi

mkdir -p "$(dirname "$destination")"
mkdir "$destination"
trap 'rm -f "$destination"/*.jar; rmdir "$destination"' 0
cp "$source_dir"/common/*.jar "$destination/"
for target in "$@"; do
    cp "$source_dir/natives/$target/$prefix-natives-$target.jar" "$destination/"
done
trap - 0
