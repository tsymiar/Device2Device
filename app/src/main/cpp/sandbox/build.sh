#!/bin/sh
# 编译 apk 硬链接兼容垫片（给 Alpine musl 用的 freestanding aarch64 DSO）。
# 产物：app/src/main/assets/sandbox/lib/nohardlink.so
# 运行时由 SandboxEnv.ensureApkCompat() 释放到 rootfs/usr/lib/nohardlink.so，
# 经 /usr/local/sbin/apk 包装脚本 LD_PRELOAD 加载。
#
# 该库跑在 Alpine(musl) 里，不能带 bionic 依赖，所以不走 Android CMake 目标，
# 而是用 NDK clang 直出：
#   clang --target=aarch64-linux-gnu -nostdlib -fPIC -shared -O2 \
#         -fno-stack-protector -fno-builtin \
#         -Wl,-soname,libnohardlink.so -Wl,-z,noexecstack \
#         -o assets/sandbox/lib/nohardlink.so nohardlink.c
#
# 用法：sh app/src/main/cpp/sandbox/build.sh
set -e

HERE=$(cd "$(dirname "$0")" && pwd)
APP=$(cd "$HERE/../../../.." && pwd)
ROOT=$(cd "$APP/.." && pwd)
OUT="$APP/src/main/assets/sandbox/lib/nohardlink.so"

# 1) 定位 NDK：ANDROID_NDK_HOME / ANDROID_NDK_ROOT / local.properties 的 sdk.dir 下最新 ndk
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [ -z "$NDK" ] && [ -f "$ROOT/local.properties" ]; then
    SDK=$(grep -E '^sdk\.dir=' "$ROOT/local.properties" | head -1 | cut -d= -f2-)
    if [ -n "$SDK" ] && [ -d "$SDK/ndk" ]; then
        NDK=$(ls -d "$SDK"/ndk/* 2>/dev/null | sort -V | tail -1)
    fi
fi
if [ -z "$NDK" ] || [ ! -d "$NDK" ]; then
    echo "build.sh: NDK not found (set ANDROID_NDK_HOME or sdk.dir in local.properties)" >&2
    exit 1
fi

# 2) 选择宿主预编译工具链目录
case "$(uname -s)" in
    Darwin) HOST=darwin-x86_64 ;;
    Linux) HOST=linux-x86_64 ;;
    MINGW*|MSYS*|CYGWIN*) HOST=windows-x86_64 ;;
    *) echo "build.sh: unsupported host $(uname -s)" >&2; exit 1 ;;
esac
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/$HOST/bin"
CC="$TOOLCHAIN/clang"
[ -x "$CC" ] || CC="$TOOLCHAIN/clang.exe"
if [ ! -x "$CC" ]; then
    echo "build.sh: clang not found under $TOOLCHAIN" >&2
    exit 1
fi

# 3) 编译（freestanding：不链接 crt/libc，DT_NEEDED 为空，musl 可直接 dlopen）
mkdir -p "$(dirname "$OUT")"
"$CC" \
    --target=aarch64-linux-gnu \
    -nostdlib \
    -fPIC \
    -shared \
    -O2 \
    -fno-stack-protector \
    -fno-builtin \
    -Wl,-soname,libnohardlink.so \
    -Wl,-z,noexecstack \
    -o "$OUT" \
    "$HERE/nohardlink.c"

# 4) 自检：必须没有任何 DT_NEEDED 依赖
READELF="$TOOLCHAIN/llvm-readelf"
if [ -x "$READELF" ]; then
    NEEDED=$("$READELF" -d "$OUT" | grep -c NEEDED || true)
    if [ "$NEEDED" -ne 0 ]; then
        echo "build.sh: unexpected DT_NEEDED in $OUT" >&2
        exit 1
    fi
fi

echo "built: $OUT"
