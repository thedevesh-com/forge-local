#!/bin/sh
cd "$(dirname "$0")" || exit 1
rm -rf out && javac -d out src/*.java && exec java -cp out App "$@"
