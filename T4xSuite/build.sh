#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "$0")"

mkdir -p .toolchain build
# Respect PATH and caller overrides; rustup's default bin is not always on PATH.
if ! command -v cargo >/dev/null && [[ -x "$HOME/.cargo/bin/cargo" ]]; then
    export PATH="$HOME/.cargo/bin:$PATH"
fi
for tool in rustc cargo cargo-clippy; do
    command -v "$tool" >/dev/null || { printf 'Missing Rust tool: %s\n' "$tool" >&2; exit 1; }
done
SDK=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/android-sdk}}
if [[ -z ${CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER:-} ]]; then
    native_linker=$(command -v aarch64-linux-android29-clang || true)
    if [[ -z "$native_linker" ]]; then
        shopt -s nullglob
        ndk_roots=("${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}" "$SDK"/ndk/* "$SDK/ndk-bundle")
        for ndk in "${ndk_roots[@]}"; do
            candidates=("$ndk"/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android29-clang)
            for candidate in "${candidates[@]}"; do [[ -x "$candidate" ]] && native_linker=$candidate; done
        done
        shopt -u nullglob
    fi
    [[ -n "$native_linker" ]] || { printf 'Set ANDROID_NDK_HOME or CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER.\n' >&2; exit 1; }
    export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$native_linker"
fi
# Cargo finds target config relative to cwd, not --manifest-path.
native_cargo() { (cd rust/t4x_core && cargo "$@" --manifest-path Cargo.toml); }
(cd rust/t4x_core && cargo clippy --manifest-path Cargo.toml --target aarch64-linux-android -- -D warnings)
native_cargo build --release --target aarch64-linux-android
mkdir -p build/staging/lib/arm64-v8a
cp rust/t4x_core/target/aarch64-linux-android/release/libt4x_core.so build/staging/lib/arm64-v8a/
native_readelf="$(dirname "$CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER")/llvm-readelf"
[[ -x "$native_readelf" ]] || native_readelf=$(command -v readelf)
"$native_readelf" -SW build/staging/lib/arm64-v8a/libt4x_core.so > build/native-sections.txt
if grep -Eq '\.symtab|\.debug_|UPX' build/native-sections.txt; then
    printf 'Native library must be stripped and unpacked.\n' >&2; exit 1
fi
"$native_readelf" -lW build/staging/lib/arm64-v8a/libt4x_core.so > build/native-segments.txt
python3 - <<'PY'
from pathlib import Path
segments = [line.split() for line in Path('build/native-segments.txt').read_text().splitlines() if line.strip().startswith('LOAD ')]
assert segments, 'Missing ELF LOAD segments'
for fields in segments:
    alignment = int(fields[-1], 16)
    assert alignment >= 16384 and alignment % 16384 == 0, fields
    assert int(fields[1], 16) % 16384 == int(fields[2], 16) % 16384, fields
print('PASS stripped arm64 ELF LOAD segments aligned to 16 KiB')
PY
artifact() {
    local group=${1//./\/} name=$2 version=$3 filename="$2-$3.jar"
    local path=".toolchain/$filename"
    if [[ ! -s "$path" ]]; then
        printf 'Downloading %s\n' "$filename" >&2
        curl -fsSL --retry 2 --max-time 180 \
            "https://repo.maven.apache.org/maven2/$group/$name/$version/$filename" -o "$path.partial"
        mv "$path.partial" "$path"
    fi
    printf '%s' "$path"
}

# Kotlin 2.0 metadata is supported by the D8 shipped with Build-Tools 35.0.0.
KOTLIN=2.0.21
compiler=$(artifact org.jetbrains.kotlin kotlin-compiler-embeddable "$KOTLIN")
stdlib=$(artifact org.jetbrains.kotlin kotlin-stdlib "$KOTLIN")
script=$(artifact org.jetbrains.kotlin kotlin-script-runtime "$KOTLIN")
reflect=$(artifact org.jetbrains.kotlin kotlin-reflect 1.6.10)
daemon=$(artifact org.jetbrains.kotlin kotlin-daemon-embeddable "$KOTLIN")
trove=$(artifact org.jetbrains.intellij.deps trove4j 1.0.20200330)
coroutines=$(artifact org.jetbrains.kotlinx kotlinx-coroutines-core-jvm 1.6.4)
annotations=$(artifact org.jetbrains annotations 24.1.0)
gson=$(artifact com.google.code.gson gson 2.13.2)
deps="$stdlib:$gson"
kotlinc() {
    java "${compiler_jvm_options[@]}" -Dkotlin.colors.enabled=false -cp "$compiler:$stdlib:$script:$reflect:$daemon:$trove:$coroutines:$annotations" \
        org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -jvm-target 1.8 "$@"
}

if [[ ${1:-} == test ]]; then
    python3 tools/check_architecture.py
    (cd rust/crates/t4x_net_core && cargo test --manifest-path Cargo.toml)
    native_cargo test
    (cd rust/t4x_core && cargo clippy --manifest-path Cargo.toml --all-targets -- -D warnings)
    native_cargo build --release
    # One bounded compiler process on a cache miss; never start compiler daemons.
    compiler_jvm_options=(-Xmx384m -XX:+UseSerialGC -XX:ActiveProcessorCount=2 -XX:TieredStopAtLevel=1)
    proxy_sources=(src/dev/t4xsuite/proxy/*.kt)
    android_proxy=(
        'src/dev/t4xsuite/proxy/AndroidCaVault.kt'
        'src/dev/t4xsuite/proxy/ProxyRuntime.kt'
        'src/dev/t4xsuite/proxy/T4xProxyService.kt'
        'src/dev/t4xsuite/proxy/T4xVpnService.kt'
    )
    filtered=()
    for source in "${proxy_sources[@]}"; do
        skip=false
        for android_source in "${android_proxy[@]}"; do [[ "$source" == "$android_source" ]] && skip=true; done
        [[ "$skip" == false ]] && filtered+=("$source")
    done
    ai_sources=(src/dev/t4xsuite/ai/*.kt)
    pure_ai=()
    for source in "${ai_sources[@]}"; do
        [[ "$source" == "src/dev/t4xsuite/ai/AiVault.kt" || "$source" == "src/dev/t4xsuite/ai/AiWindowController.kt" ]] || pure_ai+=("$source")
    done
    hub_sources=(src/dev/t4xsuite/hub/*.kt)
    pure_hub=()
    for source in "${hub_sources[@]}"; do
        [[ "$source" == "src/dev/t4xsuite/hub/HubStore.kt" ]] || pure_hub+=("$source")
    done
    fingerprint=$(python3 tests/prepare_contract_sources.py "$(java -version 2>&1)" \
        "$compiler" "$stdlib" "$script" "$reflect" "$daemon" "$trove" "$coroutines" "$annotations" "$gson")
    if [[ "$fingerprint" != cached ]]; then
        kotlinc -classpath "$deps" -d build/tests.pending.jar src/dev/t4xsuite/core/*.kt \
            "${filtered[@]}" "${pure_ai[@]}" "${pure_hub[@]}" build/test-sources/*.kt
        mv build/tests.pending.jar build/tests.jar
        python3 tests/prepare_contract_sources.py --record "$fingerprint"
    else
        printf '%s\n' 'Using cached test compilation (all test suites still run).'
    fi
    java -Djava.library.path="$PWD/rust/t4x_core/target/release" -Xmx192m -XX:+UseSerialGC -XX:ActiveProcessorCount=2 -cp "build/tests.jar:$deps" \
        dev.t4xsuite.tests.ContractBehavioralTestsKt
    python3 tests/test_ui_contract.py
    python3 tests/test_native_build.py
    exit
fi

compiler_jvm_options=(-Xmx768m)
SDK=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/android-sdk}}
TOOLS="$SDK/build-tools/35.0.0"
PLATFORM="$SDK/platforms/android-35/android.jar"
if [[ ${PREFIX:-} == */com.termux/files/usr ]]; then
    AAPT2=${AAPT2:-$(command -v aapt2 || true)}  # The desktop SDK's binary is not native to Termux.
else
    AAPT2=${AAPT2:-$TOOLS/aapt2}
fi
for path in "$PLATFORM" "$TOOLS/lib/d8.jar" "$TOOLS/lib/apksigner.jar"; do
    if [[ ! -r "$path" ]]; then printf 'Missing SDK file: %s\n' "$path" >&2; exit 1; fi
done
if [[ ! -x "$AAPT2" ]]; then printf 'Install aapt2 or set AAPT2 to its full path.\n' >&2; exit 1; fi

WEBKIT_AAR=".toolchain/webkit-1.12.1.aar"
WEBKIT_JAR=".toolchain/webkit-1.12.1.jar"
if [[ ! -s "$WEBKIT_JAR" ]]; then
    curl -fsSL --retry 2 --max-time 120 \
        "https://dl.google.com/dl/android/maven2/androidx/webkit/webkit/1.12.1/webkit-1.12.1.aar" -o "$WEBKIT_AAR.partial"
    mv "$WEBKIT_AAR.partial" "$WEBKIT_AAR"
    unzip -p "$WEBKIT_AAR" classes.jar > "$WEBKIT_JAR"
fi

"$AAPT2" compile --dir res -o build/resources.zip
"$AAPT2" link -I "$PLATFORM" --manifest AndroidManifest.xml -A assets \
    -o build/unsigned-res.apk build/resources.zip
kotlinc -classpath "$PLATFORM:$deps:$WEBKIT_JAR" -d build/app.jar src/dev/t4xsuite/{core,proxy,ui,ai,hub}/*.kt
java -Xmx768m -cp "$TOOLS/lib/d8.jar" com.android.tools.r8.D8 --min-api 29 \
    --lib "$PLATFORM" --output build/dex.zip build/app.jar "$stdlib" "$gson" "$WEBKIT_JAR"
python3 tools/package_apk.py build/unsigned-res.apk build/dex.zip build/unsigned.apk

if [[ -z "${T4X_KEYSTORE:-}" ]]; then
    # Load defaults in a subshell so explicit environment credentials always win.
    signing_env="$HOME/.t4x_signing/signing.env"
    [[ -r "$signing_env" ]] || signing_env="/root/.t4x_signing/signing.env"
    if [[ -r "$signing_env" ]]; then
        mapfile -d '' -t signing_defaults < <(
            source "$signing_env"
            printf '%s\0' "${T4X_KEYSTORE:-}" "${T4X_KEY_ALIAS:-}" "${T4X_STORE_PASS:-}" "${T4X_KEY_PASS:-}"
        )
        T4X_KEYSTORE=${T4X_KEYSTORE:-${signing_defaults[0]:-}}
        T4X_KEY_ALIAS=${T4X_KEY_ALIAS-${signing_defaults[1]:-}}
        T4X_STORE_PASS=${T4X_STORE_PASS-${signing_defaults[2]:-}}
        T4X_KEY_PASS=${T4X_KEY_PASS-${signing_defaults[3]:-}}
    fi
fi
if [[ -z "${T4X_KEYSTORE:-}" || -z "${T4X_KEY_ALIAS:-}" || \
      -z "${T4X_STORE_PASS:-}" || -z "${T4X_KEY_PASS:-}" || ! -r "${T4X_KEYSTORE:-}" ]]; then
    printf '%s\n' '[*] Release signing credentials not found. Falling back to debug keystore...'
    T4X_KEYSTORE="$HOME/.android/debug.keystore"
    if [[ ! -f "$T4X_KEYSTORE" ]]; then
        mkdir -p "$HOME/.android"
        keytool -genkey -v -keystore "$T4X_KEYSTORE" -storepass android \
            -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 \
            -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
    fi
    T4X_KEY_ALIAS="androiddebugkey"
    T4X_STORE_PASS="android"
    T4X_KEY_PASS="android"
fi
rm -f build/t4x-suite-debug.apk
export T4X_STORE_PASS T4X_KEY_PASS
java -jar "$TOOLS/lib/apksigner.jar" sign --ks "$T4X_KEYSTORE" --ks-key-alias "$T4X_KEY_ALIAS" \
    --ks-pass "env:T4X_STORE_PASS" --key-pass "env:T4X_KEY_PASS" \
    --v1-signing-enabled false --v2-signing-enabled true --v3-signing-enabled false \
    --v4-signing-enabled false --alignment-preserved true --out build/T4xSuite.apk build/unsigned.apk
java -jar "$TOOLS/lib/apksigner.jar" verify --verbose build/T4xSuite.apk
python3 tools/package_apk.py --verify build/T4xSuite.apk
printf '\nAPK: %s/build/T4xSuite.apk\n' "$PWD"
