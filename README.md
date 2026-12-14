# aidoku-kit

A lightweight, UI-agnostic Android library to fetch Aidoku repositories, unpack `.aix` extensions, and run Aidoku `.wasm` sources natively using **WAMR (WebAssembly Micro Runtime)**.

## Features

- **Repository & `.aix` Installer**: Parses Aidoku `index.min.json` / `index.json` repositories and safely extracts `Payload/main.wasm`, `source.json`, `filters.json`, and `settings.json`.
- **WAMR Native Engine**: Embeds Bytecode Alliance's `wasm-micro-runtime` (Fast Interpreter) via CMake/NDK (`arm64-v8a`, `armeabi-v7a`, `x86_64`) with a low per-source RAM footprint (~2–5 MB) and an LRU instance cache.
- **Aidoku Host ABI Bridge**: Wires `std`, `net`, `html`, `json`, `defaults`, and `aidoku` host functions to your app's `OkHttpClient`, `Jsoup`, `kotlinx.serialization.json`, and `SharedPreferences`.

## Usage in Your App (e.g., Tarina)

```kotlin
val aidokuKit = AidokuKit.Builder(context)
    .httpClient(tarinaOkHttpClient) // Reuse your CookieJar, Cloudflare, UA interceptors
    .maxCachedSources(4)            // Keep at most 4 WAMR instances in RAM
    .build()

// 1. Fetch repo index
val repo = aidokuKit.fetchRepository("https://aidoku-community.github.io/sources/index.min.json")

// 2. Install an .aix package
val installed = aidokuKit.installSource(repo.baseUrl, repo.sources.first())

// 3. Load & query the source
val source = aidokuKit.getOrLoadSource(installed)
val page1 = source.getMangaList(page = 1)
val details = source.getMangaDetails(page1.manga.first())
val chapters = source.getChapterList(details)
val pages = source.getPageList(chapters.first())
```

## Requirements

- Android SDK (`minSdk = 24`, `compileSdk = 35`)
- Android NDK & CMake `3.22.1` (WAMR is fetched automatically via CMake `FetchContent`)
