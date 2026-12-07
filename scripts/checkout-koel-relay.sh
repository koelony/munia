#!/usr/bin/env bash
set -euo pipefail

if [[ -z "${KOEL_RELAY_DEPLOY_KEY:-}" ]]; then
  echo "::error::Cargo needs the private KoelRelay sibling. Set the read-only KOEL_RELAY_DEPLOY_KEY secret and rerun from a trusted branch. Fork PRs do not receive that secret."
  exit 1
fi
[[ "${KOEL_RELAY_REVISION:-}" =~ ^[0-9a-f]{40}$ ]] || {
  echo "::error::Invalid KoelRelay revision. Check .github/koel-cloud.json."
  exit 1
}
umask 077
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
printf '%s\n' "$KOEL_RELAY_DEPLOY_KEY" > "$scratch/key"
unset KOEL_RELAY_DEPLOY_KEY
# GitHub's published ED25519 host key. See https://docs.github.com/en/authentication/keeping-your-account-and-data-secure/githubs-ssh-key-fingerprints
printf '%s\n' 'github.com ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl' > "$scratch/known_hosts"
export GIT_SSH_COMMAND="ssh -F /dev/null -o IdentitiesOnly=yes -o BatchMode=yes -o StrictHostKeyChecking=yes -o UserKnownHostsFile=\"$scratch/known_hosts\" -i \"$scratch/key\""
sibling="$GITHUB_WORKSPACE/../koel-relay"
if [[ -e "$sibling" ]]; then
  echo "::error::The KoelRelay sibling already exists. Use a fresh runner workspace."
  exit 1
fi
git init --quiet "$sibling"
git -C "$sibling" fetch --quiet --no-tags --depth 1 git@github.com:koelony/koel-relay.git "$KOEL_RELAY_REVISION"
git -C "$sibling" checkout --quiet --detach FETCH_HEAD
test "$(git -C "$sibling" rev-parse HEAD)" = "$KOEL_RELAY_REVISION"
