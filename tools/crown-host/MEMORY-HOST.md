# 构建 Crown 专用 Sunshine 测试主机

测试主机在 `emit_keyboard_update()` 处以内存记录器接收输出，同时禁止创建平台键盘并拦截 Unicode 文本输出。它只用于本地实验。`lab.py` 通过临时目录启动它，保留正常的加密、视频、控制通道、键盘去重和异步断线清理。测试完成后删除临时配置及证书。

下列命令在 Windows MSYS2 UCRT64 终端执行。需要 Git、CMake、Ninja、Windows Node.js/npm 和 UCRT64 版 GCC、Boost、cppwinrt、curl-winssl、miniupnpc、nlohmann-json、libvpl、OpenSSL、Opus、MinHook、pkgconf。使用 `sunshine` 目标，关闭托盘、安装包、文档和单元测试构建。`lab.py` 复用已安装 Sunshine 的静态资源。

从 Android 仓库根目录开始，使用独立的构建目录。

```bash
patch_file="$PWD/tools/crown-host/sunshine-memory.patch"
root=$(mktemp -d)
cd "$root"
git clone https://github.com/LizardByte/Sunshine.git src
cd src
git checkout --detach dfa9e884978398f23d2f63dd987b9d554fa4d68e
git submodule update --init --depth 1 --jobs 6 -- third-party/{Simple-Web-Server,ViGEmClient,build-deps,libdisplaydevice,libvirtualhid,lizardbyte-common,moonlight-common-c,nvapi}
git -C third-party/moonlight-common-c submodule update --init --depth 1 -- enet nanors
git -C third-party/libvirtualhid submodule update --init --depth 1 -- third-party/lizardbyte-common
git apply --check "$patch_file"
git apply "$patch_file"
```

使用 `build-deps` 对应的 `v2026.910.121303` 发布包。三个 NVENC 头文件版本与该依赖的 `package-lock.cmake` 一致。

```bash
curl -fL https://github.com/LizardByte/build-deps/releases/download/v2026.910.121303/Windows-AMD64-ffmpeg.tar.gz -o ../ffmpeg.tar.gz
echo 'ee79a7a295e8fbd24305a3f4ec94a06f550e0b52f49cb1c4535f649e2dd8b234  ../ffmpeg.tar.gz' | sha256sum -c - && tar -C .. -xzf ../ffmpeg.tar.gz
git clone --depth 1 -b n11.0.10.3 https://github.com/FFmpeg/nv-codec-headers.git ../nv11
git clone --depth 1 -b n12.0.16.2 https://github.com/FFmpeg/nv-codec-headers.git ../nv12
git clone --depth 1 -b n13.0.19.1 https://github.com/FFmpeg/nv-codec-headers.git ../nv13
export BUILD_VERSION=2026.914.233613 BRANCH=crown-test
kit=$(cygpath -m "$root")
cmake -S . -B cmake-build-crown -G Ninja -DBUILD_TESTS=OFF -DBUILD_DOCS=OFF \
  -DSUNSHINE_ENABLE_TRAY=OFF -DSUNSHINE_USE_STATIC_QT=OFF -DSUNSHINE_SYSTEM_VULKAN_HEADERS=ON \
  -DCMAKE_BUILD_TYPE=Release '-DCMAKE_CXX_FLAGS_RELEASE=-O0 -DNDEBUG -Wa,-mbig-obj' \
  '-DCMAKE_C_FLAGS_RELEASE=-O1 -DNDEBUG' -DCMAKE_POLICY_VERSION_MINIMUM=3.5 \
  -DFFMPEG_PREPARED_BINARIES="$kit/ffmpeg" -DCPM_nv_codec_headers_11_SOURCE="$kit/nv11" \
  -DCPM_nv_codec_headers_12_SOURCE="$kit/nv12" -DCPM_nv_codec_headers_13_SOURCE="$kit/nv13"
cmake --build cmake-build-crown --target sunshine --parallel 3
cp cmake-build-crown/sunshine.exe ../Sunshine-Crown-Repeat.exe
```

将生成的 `Sunshine-Crown-Repeat.exe` 路径交给 [README.md](README.md) 中的 `--memory-host`。不指定 `key_repeat_delay` 和 `key_repeat_frequency`，让 Sunshine 使用内置默认值。启动日志必须出现 `CROWN_MEMORY_KEYBOARD_V2 enabled=1 repeatMs=500 hz=24.9`。独立测试应用仍然使用 `emulator-5574`。脚本以本地服务检查点控制网络，仅在客户端清理、定时任务取消和主机释放都通过后恢复转发。
