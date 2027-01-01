# Algorithm plugin examples

Each example multiplies the selected meshes' opacity by `factor`. Apply two instances to check composition (multiplication commutes, so this example does not verify order-sensitive behavior). The worker stays alive between requests. These are algorithm examples, not editor extensions.

Packages built from this directory use version `1.0.1`. The worker reads opacity from `meshes` and emits commands only for mesh IDs in `targets`. Keep any installed `1.0.0` required by an existing project. For a new instance, choose `1.0.1`.

Build on the plugin author's computer, then install the resulting ZIP through Preferences → Algorithm plugins or `plugin_install`. Installation never compiles source or runs setup scripts.

## Build and package

- Python: put `worker.py`, `sdk.py`, a redistributable Python interpreter and its standard library in a payload directory. Use `runtime/python.exe worker.py` as the packaged command. Do not point at an interpreter outside the package. Include the runtime's license.
- Kotlin: `gradlew buildPluginExample` produces `build/plugin-example/worker.jar`, a standalone JVM worker. Package it with platform `jvm` and command `$JAVA -jar worker.jar`. The application supplies Java.
- Rust: `cargo build --release --manifest-path extensions/examples/rust/Cargo.toml`; copy the executable into the payload directory.
- C: compile `c/worker.c`, for example `cc -O2 -o worker c/worker.c`.
- C++: compile `cpp/worker.cpp`, for example `c++ -O2 -o worker cpp/worker.cpp`.
- C#: `dotnet publish extensions/examples/csharp/Worker.csproj -c Release -r win-x64 --self-contained true -o build/plugin-payload/csharp`; package the entire published directory, including runtime notices/licenses.

Native binaries must include their redistributable runtime dependencies (or use static runtime linkage). Build separately for each OS/architecture. The C-compatible protocol helper also works in C++.

Package an already-built payload:

```shell
python extensions/examples/package.py --payload build/plugin-payload/c --output build/plugins/c.zip --language c --platform windows-x86_64 worker.exe
python extensions/examples/package.py --payload build/plugin-example --output build/plugins/kotlin.zip --language kotlin --platform jvm -- '$JAVA' -jar worker.jar
```

Check a built worker with `python3 extensions/examples/test_fade.py -- java -jar build/plugin-example/worker.jar`. Substitute the worker command for the other languages. The check sends four requests to one process and verifies the exact mesh IDs and opacity values in each response.

For Git installation, commit the **contents** of the ZIP, including `plugin.json`, at the repository root of a dedicated distribution branch. Do not put build scripts or unlisted source files in that package. Use `ref` to choose a branch, tag or commit; the installer records the resolved commit. No submodules are fetched.

See the plugin protocol for requests, buffers, deterministic IDs, response operations and limitations: [中文](../../docs/zh/guide/ALGORITHM_PLUGINS.md) · [English](../../docs/en/guide/ALGORITHM_PLUGINS.md) · [한국어](../../docs/ko/guide/ALGORITHM_PLUGINS.md) · [日本語](../../docs/ja/guide/ALGORITHM_PLUGINS.md).
