#!/usr/bin/env bash
# Adds files to the GitHub release of a tag without ever replacing one (#58): a file that is
# already there must have the same contents (a repeated job), else the upload fails. To publish
# other files under a tag, delete the old ones on the release page first.
#   scripts/release-upload.sh TAG FILE...     (GH_TOKEN and GITHUB_REPOSITORY as in Actions)
set -euo pipefail
tag=$1; shift
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
there=$(gh release view "$tag" --repo "$GITHUB_REPOSITORY" --json assets --jq '.assets[].name')
for f in "$@"; do
  name=$(basename "$f")
  if grep -qxF -- "$name" <<<"$there"; then
    gh release download "$tag" --repo "$GITHUB_REPOSITORY" -p "$name" -O "$tmp/$name" --clobber
    cmp -s "$f" "$tmp/$name" || { echo "::error::$name is already on release $tag with other contents"; exit 1; }
    echo "$name: already there"
  else
    gh release upload "$tag" --repo "$GITHUB_REPOSITORY" "$f"
  fi
done
