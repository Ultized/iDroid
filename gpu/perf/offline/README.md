# Offline GPU replay

This benchmark runs the patched metal2vulkan runtime directly on Vulkan. It needs no
guest, Apple files, display surface or ADB connection. It replays deterministic opaque
layers at 2364 × 1672. It measures a subset of the display workload. It excludes shader
translation, transparency, blur, text rasterization, IPC, SurfaceFlinger and vsync.

## Build and run

From the repository root, prepare the pinned sources with the project toolchain
([GPU build instructions](../../README.md)). Use a separate Cargo output directory
so that generated files stay out of the source tree.

```sh
bash scripts/gpu-sources.sh metal2vulkan
export CARGO_TARGET_DIR="$PWD/work/rtarget"
cargo build --locked --release --manifest-path gpu/perf/offline/Cargo.toml
work/rtarget/release/idroid-offline "780M" 1200 > work/780m.csv
python gpu/perf/offline/summarize.py work/780m.csv
```

The first argument matches part of the Vulkan device name, case-insensitively.
Omit both arguments to use the first supported device and 360 frames. The second
argument is frames per scene per mode. Use a release build and check the exit code.
The device and driver go to stderr. Once dependencies are available, add
`--offline` to the build. In PowerShell set `$env:CARGO_TARGET_DIR="$PWD/work/rtarget"`
and run `work/rtarget/release/idroid-offline.exe`. PowerShell 7.4 or later supports
direct native stdout redirection. The same source builds for Android with the project
NDK linker and `--target aarch64-linux-android`. The binary can run under adb shell
without touching a running guest. Capture stdout separately from the driver's stderr.

## What the numbers mean

Five BGRA8 textures hold generated patterns. The composition target is a Private
heap texture, exercising the disjoint-memory fallback on devices that need it.
Both modes finish with a full-size output copy. Each frame records blits, commits a
command buffer, waits for completion and checks the error. One frame is in flight.

- `full` rebuilds every layer in order.
- `retained` starts with a full frame, then uses the previous contents. Composite
  moves two windows behind a fixed opaque foreground. Drag moves a panel and its
  content together. Both restore only exposed strips. Scroll changes only the
  content viewport. These optimizations rely on knowledge of opaque bounds and a
  retained surface. The runtime cannot infer these facts from arbitrary guest commands.

Each mode warms up for 102 frames. Eight checkpoints including direction reversals,
and the last timed frame, are read back and compared byte for byte with a CPU full
redraw. Upload, verification and CSV output are outside the timed interval. A mismatch
aborts the run. Each mode starts its measurement with a full redraw.

The summary uses nearest-rank frame times in ms. FPS is 1e9 divided by mean wall time
in ns, an uncapped throughput. Late counts frames over 1/120 s. GPU time comes from
the runtime command buffer timestamps. MPix counts destination pixels, including
overdraw and the output copy. The separate Heap microbenchmark times 200 batches
of 256 size queries cycling through five complete descriptors. This amplifies the
cost of repeated queries and makes no assumption about how often the guest calls them.

For comparison pass an existing `gpu-host.log` to the same Python script. Its display
delivery windows and swap-to-picture summaries are distinct. These logs cannot yield
per-frame percentiles or identify which app was being moved.
