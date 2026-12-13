#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
THIRD_PARTY_DIR="${ROOT_DIR}/THIRD_PARTY_LICENSES"
mkdir -p "${THIRD_PARTY_DIR}"

fetch_file() {
  local url="$1"
  local dest="$2"
  echo "Fetching ${dest} <- ${url}"
  curl -fsSL -L "${url}" -o "${dest}"
}

# Project license (GNU AGPL-3.0-or-later)
fetch_file \
  "https://www.gnu.org/licenses/agpl-3.0.txt" \
  "${ROOT_DIR}/LICENSE"

# Third-party upstream licenses pinned to commits/tags used in CI & build scripts
fetch_file \
  "https://raw.githubusercontent.com/CluvexStudio/Aether/88393a60b4976f334446ce59f125fa7426fa4ec7/LICENSE" \
  "${THIRD_PARTY_DIR}/Aether-LICENSE.txt"

fetch_file \
  "https://raw.githubusercontent.com/armanlife/arman-vpn-client/984fcea2a2380bb9f591a52d60accb70f5726a7d/LICENSE" \
  "${THIRD_PARTY_DIR}/arman-vpn-client-LICENSE.txt"

fetch_file \
  "https://raw.githubusercontent.com/clubapp8/8vpn/main/LICENSE" \
  "${THIRD_PARTY_DIR}/8vpn-LICENSE.txt"

fetch_file \
  "https://raw.githubusercontent.com/SagerNet/sing-box/v1.12.25/LICENSE" \
  "${THIRD_PARTY_DIR}/sing-box-LICENSE.txt"

fetch_file \
  "https://raw.githubusercontent.com/heiher/hev-socks5-tunnel/2.20.0/LICENSE" \
  "${THIRD_PARTY_DIR}/hev-socks5-tunnel-LICENSE.txt"

fetch_file \
  "https://raw.githubusercontent.com/Psiphon-Labs/psiphon-tunnel-core/master/LICENSE" \
  "${THIRD_PARTY_DIR}/psiphon-tunnel-core-LICENSE.txt"

fetch_file \
  "https://gitlab.torproject.org/tpo/anti-censorship/pluggable-transports/lyrebird/-/raw/main/LICENSE" \
  "${THIRD_PARTY_DIR}/lyrebird-LICENSE.txt"

echo "Done. Saved LICENSE and third-party license texts under ${THIRD_PARTY_DIR}."
