#!/usr/bin/env bash
set -euo pipefail

# Reproducible build script for sing-box libbox.aar from pinned SagerNet/sing-box source.
# Output: app/libs/libbox.aar (gitignored; bundled optionally by CI or local builds).
#
# Verified upstream toolchain for SagerNet/sing-box v1.14.0:
#   - Go 1.25.5+ (go.mod specifies `go 1.25.5`)
#   - SagerNet/gomobile v0.1.13 (Makefile `lib_install` pins @v0.1.13)
#   - Android SDK + NDK 28.0.13004108 (via ANDROID_NDK_HOME or ANDROID_HOME/ndk/28.0.13004108)
#   - Java 17+ (`openjdk 17`)

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_AAR="${ROOT_DIR}/app/libs/libbox.aar"
SING_BOX_REF="${SING_BOX_REF:-v1.14.0}"
GOMOBILE_REF="${GOMOBILE_REF:-v0.1.13}"
BUILD_TAGS="${BUILD_TAGS:-with_gvisor,with_quic,with_wireguard,with_utls,with_clash_api,badlinkname,tfogo_checklinkname0}"

if [[ -f "${OUT_AAR}" && "${FORCE_REBUILD:-false}" != "true" ]]; then
  echo "==> ${OUT_AAR} already exists (set FORCE_REBUILD=true to overwrite)."
  unzip -l "${OUT_AAR}" | grep -E "jni/.*/lib(box|gojni)\.so" || true
  ls -lh "${OUT_AAR}"
  exit 0
fi

if ! command -v go >/dev/null 2>&1; then
  echo "ERROR: Go toolchain not found. Install Go 1.25.5+ first." >&2
  exit 1
fi

SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "${ANDROID_NDK_HOME:-}" && -n "${SDK_ROOT}" && -d "${SDK_ROOT}/ndk" ]]; then
  LATEST_NDK="$(ls -1 "${SDK_ROOT}/ndk" | sort -V | tail -n 1 || true)"
  if [[ -n "${LATEST_NDK}" ]]; then
    export ANDROID_NDK_HOME="${SDK_ROOT}/ndk/${LATEST_NDK}"
  fi
fi
if [[ -z "${ANDROID_NDK_HOME:-}" || ! -d "${ANDROID_NDK_HOME}" ]]; then
  echo "ERROR: Android NDK not found. Set ANDROID_NDK_HOME or install NDK 28.0.13004108 under ANDROID_HOME/ndk." >&2
  exit 1
fi

echo "==> Toolchain:"
go version
echo "    ANDROID_NDK_HOME=${ANDROID_NDK_HOME}"
echo "    SING_BOX_REF=${SING_BOX_REF}"
echo "    GOMOBILE_REF=${GOMOBILE_REF}"
echo "    BUILD_TAGS=${BUILD_TAGS}"

WORK_DIR="$(mktemp -d)"
trap 'rm -rf "${WORK_DIR}"' EXIT

echo "==> Installing pinned SagerNet gomobile (${GOMOBILE_REF})..."
go install "github.com/sagernet/gomobile/cmd/gomobile@${GOMOBILE_REF}"
go install "github.com/sagernet/gomobile/cmd/gobind@${GOMOBILE_REF}"
export PATH="$(go env GOPATH)/bin:${PATH}"
gomobile init

echo "==> Cloning SagerNet/sing-box (${SING_BOX_REF})..."
git clone --depth 1 --branch "${SING_BOX_REF}" https://github.com/SagerNet/sing-box.git "${WORK_DIR}/sing-box"

mkdir -p "$(dirname "${OUT_AAR}")"
(
  cd "${WORK_DIR}/sing-box"
  echo "==> Compiling libbox.aar (arm64-v8a, armeabi-v7a, x86_64)..."
  SING_BOX_VERSION="${SING_BOX_REF#v}"
  gomobile bind -v \
    -target "android/arm64,android/arm,android/amd64" \
    -androidapi 26 \
    -javapkg=io.nekohasekai \
    -libname=box \
    -trimpath \
    -buildvcs=false \
    -ldflags "-X github.com/sagernet/sing-box/constant.Version=${SING_BOX_VERSION} -X runtime.godebugDefault=multipathtcp=0,tlssha1=1,tlsunsafeekm=1 -s -w -buildid= -checklinkname=0" \
    -tags "${BUILD_TAGS}" \
    -o "${OUT_AAR}" \
    ./experimental/libbox
)

echo "==> Verifying shipped ABIs inside ${OUT_AAR}..."
AAR_CONTENTS="$(unzip -l "${OUT_AAR}")"
for abi in arm64-v8a armeabi-v7a x86_64; do
  if ! grep -Eq "jni/${abi}/lib(box|gojni)\.so" <<<"${AAR_CONTENTS}"; then
    echo "ERROR: Missing jni/${abi}/libbox.so in ${OUT_AAR}" >&2
    echo "==> Found JNI entries:" >&2
    grep -E "jni/" <<<"${AAR_CONTENTS}" >&2 || true
    rm -f "${OUT_AAR}"
    exit 1
  fi
done

echo "==> Built ${OUT_AAR} successfully:"
ls -lh "${OUT_AAR}"
echo "${AAR_CONTENTS}" | grep -E "jni/.*/lib(box|gojni)\.so"
