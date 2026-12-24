#!/usr/bin/env bash
# Uploads the update files of one platform (everything in the jpack release folder except the manifest, which the
# workflow uploads last) to the release $TAG.
#
# The Windows and the Linux job both upload the client and the launcher jar: they are the very same files (built once by
# the `client` job), so they have the same name. A file that is already on the release is left alone instead of being
# deleted and uploaded again, which would leave a moment in which the other job's manifest names a missing file. Part
# names carry no hash, so "already there" is checked against the SHA-256 GitHub reports for the asset: a file with the
# same name and different bytes fails the job instead of leaving the two manifests disagreeing.
#
# Both jobs can also be uploading the same file at the same moment. GitHub then refuses one of them, and the file only
# shows up once the other has finished: the refused job waits for it, and tries again if it never comes.
set -euo pipefail

dir="${1:?usage: upload-parts.sh <release folder>}"

# The sha256 GitHub holds for the asset called $1, or nothing when there is no such asset or it is still being uploaded.
remote_sha() {
  gh release view "$TAG" -R "$GITHUB_REPOSITORY" --json assets \
    -q ".assets[] | select(.name == \"$1\" and .state == \"uploaded\") | .digest // \"\" | sub(\"^sha256:\"; \"\")"
}

# Waits up to a minute for the other job to finish uploading $1; prints its sha256, or nothing if it did not come.
wait_for_other_job() {
  local sha
  for _ in {1..12}; do
    sleep "${WAIT_SECONDS:-5}"
    sha="$(remote_sha "$1" || true)"
    if [ -n "$sha" ]; then echo "$sha"; return; fi
  done
}

find "$dir" -type f ! -name 'jpack-*.json' -print0 | while IFS= read -r -d '' file; do
  name="$(basename "$file")"
  local_sha="$(sha256sum "$file" | cut -d' ' -f1)"
  remote="$(remote_sha "$name")"
  if [ -z "$remote" ]; then
    for attempt in 1 2 3; do
      # The last attempt also replaces what an upload that broke off may have left behind.
      clobber=(); [ "$attempt" -lt 3 ] || clobber=(--clobber)
      if gh release upload "$TAG" "$file" ${clobber[@]+"${clobber[@]}"} -R "$GITHUB_REPOSITORY"; then continue 2; fi
      echo "upload of $name refused (attempt $attempt), checking whether the other job is uploading it"
      remote="$(wait_for_other_job "$name")"
      [ -z "$remote" ] || break
    done
    [ -n "$remote" ] || { echo "upload failed: $name" >&2; exit 1; }
  fi
  if [ "$remote" = "$local_sha" ]; then
    echo "already on the release: $name"
  elif [ "${REPLACE_EXISTING:-}" = "true" ]; then
    # A manual rebuild of a release: whatever is on it gets replaced.
    gh release upload "$TAG" "$file" --clobber -R "$GITHUB_REPOSITORY"
  else
    echo "$name is on the release with different content (release $remote, this build $local_sha)" >&2
    exit 1
  fi
done
