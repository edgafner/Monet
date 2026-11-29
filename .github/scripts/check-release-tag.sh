#!/bin/sh
# Fails a release whose tag differs from the version publishPlugin would publish (gradle.properties `version`).
# Usage: check-release-tag.sh <release tag> <version>
set -eu

if [ "$#" -ne 2 ]; then
  echo "usage: check-release-tag.sh <release tag> <version>" >&2
  exit 2
fi

tag=$1
version=$2

if [ "$tag" != "$version" ]; then
  echo "release tag '$tag' does not match version '$version' in gradle.properties" >&2
  exit 1
fi

echo "release tag '$tag' matches version '$version'"
