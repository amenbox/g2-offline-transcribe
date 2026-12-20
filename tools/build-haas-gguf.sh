#!/usr/bin/env bash
# Builds Third Intelligence's haas-gguf for arm64 Android and puts it where Gradle packages it.
# Needs git, CMake 3.18+, Ninja and an Android NDK (ANDROID_NDK_HOME).
set -euo pipefail

HAAS_COMMIT=b4c7a4febb51c91ca8ec9d11e1851ae61022866c
: "${ANDROID_NDK_HOME:?set ANDROID_NDK_HOME to an Android NDK}"

root=$(cd "$(dirname "$0")/.." && pwd)
work="$root/build/haas-gguf"
out="$root/app/src/main/jniLibs/arm64-v8a"

if [ ! -d "$work/src/.git" ]; then
    mkdir -p "$work/src"
    git -C "$work/src" init -q
    git -C "$work/src" remote add origin https://github.com/third-intelligence/Haas-ASR
fi
git -C "$work/src" fetch -q --depth 1 origin "$HAAS_COMMIT"
git -C "$work/src" checkout -q -f FETCH_HEAD

# Let the app choose how often a draft is re-read (upstream: a fixed 0.25 s).
main="$work/src/ondevice/gguf/src/main.cpp"
sed -i 's/open_stream, phrases, live::kDefaultReadInterval,/open_stream, phrases, std::getenv("HAAS_READ_INTERVAL") ? std::atof(std::getenv("HAAS_READ_INTERVAL")) : live::kDefaultReadInterval,/' "$main"
grep -q HAAS_READ_INTERVAL "$main" || { echo "could not patch $main" >&2; exit 1; }

# The CPU features here must match HaasModelManager.isSupported.
cmake -S "$work/src/ondevice/gguf" -B "$work/build" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-31 -DANDROID_STL=c++_static \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_EXE_LINKER_FLAGS="-Wl,-z,max-page-size=16384" \
    -DGGML_NATIVE=OFF -DGGML_OPENMP=OFF -DGGML_LLAMAFILE=OFF \
    -DGGML_CPU_ARM_ARCH=armv8.2-a+dotprod+i8mm+fp16
cmake --build "$work/build" --target haas-gguf -j

mkdir -p "$out"
cp "$(find "$work/build" -type f -name haas-gguf | head -1)" "$out/libhaas_gguf.so"

# Both licenses ask for their text to be passed on with the binary.
licenses="$root/app/src/main/assets/licenses"
mkdir -p "$licenses"
cp "$work/src/LICENSE" "$licenses/Haas-ASR.txt"
cp "$work/build/_deps/ggml-src/LICENSE" "$licenses/ggml.txt"
echo "built $out/libhaas_gguf.so"
