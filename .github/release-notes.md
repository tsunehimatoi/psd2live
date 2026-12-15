## v3.14.1 · 2026-12-15

### 修复与改进

- **非预览编辑模式渲染与交互性能大幅提升**：拆分画布原画与覆盖层重绘通道并跳过空 MSAA 通道，OpenGL 画布原生支持嵌套图层组与蒙版离屏 FBO 合成（含编组/剪贴蒙版的模型不再回退软件渲染）；消除悬停、平移、缩放与参数拖动时的冗余界面重组，结合帧内悬停与拖拽合并、网格边界缓存、刘海透视层对象复用及增量式变形求值，显著提升复杂模型在编辑模式下的变形拖拽与拾取帧率。
- **工程冷启动打开、保存与贴图管线加速**：优化 v3 `.psd2live` 工程打开与保存 I/O（无锁 ZIP 索引读取、流式 PNG 解码校验、零拷贝保存与受控内存并行帧压缩），并行化贴图重采样、预乘 Alpha 与图集合成并将大图转换移出界面线程；修复打开含内嵌插件工程时的偶发冲突及看图灯箱解码状态提示。
- **Cubism 预览加载、修改器并发求值与界面细节修复**：将 Cubism 预览模型准备移出界面线程并分块上传贴图，避免切换预览卡顿；修复窗口隐藏或关闭后 GPU 帧等待空转占用 CPU 的问题；修改器栈波次求值改用有界工作池并同步缓存；修复层级面板关系箭头越界裁剪与绘制顺序标尺的缩放自适应排版。
- **设备启动兼容性与闪退自动恢复强化**：桌面发行包默认垃圾回收器由 ZGC 切换为兼容性更广的 G1GC（解决旧版 Windows 10/LTSC、受限虚拟内存映射及大内存 Linux `vm.max_map_count` 环境下无法启动的问题）；新增图形启动崩溃自动降级哨兵（遇到显卡驱动或 4x MSAA 异常闪退时，下次启动自动降级至无 MSAA 安全模式乃至纯软件渲染）；为低于 OpenGL 3.3 的显卡驱动、`/tmp` `noexec` 受限临时目录、中文/Unicode Windows 用户目录 Cubism 原生库路径及 macOS 13/14 动态库兼容目标补齐兜底保护。

Windows x64 和 Linux 安装包含 Cubism 预览，Windows ARM64 和 macOS 使用内置预览渲染器；无头便携包自带精简运行时，跨平台 Fat JAR 需本机安装 Java 25+。

<details>
<summary>English</summary>

## v3.14.1 · 2026-12-15

### Fixes & Improvements

- **Major Edit-Mode Canvas Rendering & Interaction Speedup.** Decoupled base artwork passes from the 4x MSAA overlay layer and added native nested layer-group and 8-bit mask FBO compositing in the OpenGL canvas renderer so grouped/clipped rigs stay on GPU compositing instead of falling back to software rendering. Removed redundant Compose recompositions during hover, pan, zoom, and parameter scrubbing, and added intra-frame hover/drag coalescing, mesh boundary caching, See-Through drawable reuse, and incremental deform evaluation for smooth dragging on complex rigs.
- **Faster Cold Project Open/Save & Texture Pipeline.** Accelerated v3 `.psd2live` open and save I/O with lock-free ZIP index reads, streaming PNG decoding and SHA-256 verification, zero-copy `transferTo` saves, and memory-bounded parallel frame compression; parallelized raster resampling, alpha premultiplication, and atlas compositing while offloading heavy image conversions off the UI thread; fixed a workspace conflict race when opening projects with embedded plugins and added a decoding indicator in the image lightbox.
- **Smoother Cubism Preview Loads, Bounded Modifier Evaluation & UI Polish.** Offloaded Cubism preview model preparation off the UI thread with chunked RGBA texture uploads, suspended GPU frame waiting cleanly when windows are hidden or disposed, switched modifier wave evaluation to a bounded worker pool with synchronized memo caches, and fixed hierarchy relationship arrow clipping and adaptive draw-order ruler layout across zoom levels.
- **Broadened Device Startup Compatibility & Crash Auto-Recovery.** Switched packaged desktop JVM defaults from ZGC to universal G1GC (fixing pre-launch VM aborts on older Windows 10/LTSC builds, hooked memory APIs, and 64 GB+ Linux hosts hitting `vm.max_map_count` limits); added progressive graphics startup crash recovery that automatically degrades from 4x MSAA to safe single-sampled rendering and full software rendering after an interrupted GPU driver init; hardened `< OpenGL 3.3` capability checks, `noexec` `/tmp` native extraction fallbacks, wide-char Unicode Windows paths in `live2d_renderer.dll`, and `MACOSX_DEPLOYMENT_TARGET=13.0` for macOS Ventura/Sonoma.

Windows x64 and Linux packages include Cubism preview. Windows ARM64 and macOS use the built-in preview renderer. Headless portable bundles include a minimal runtime; the cross-platform Fat JAR requires Java 25+.

</details>
