# Optional Kome-TTS assets

[Setup](../../scripts/setup-kome-tts.ps1) reads [manifest.json](manifest.json) and verifies the downloaded bytes against the listed SHA-256 digests. Git tracks only the metadata and Echo Muse integration. The cache lives in `downloads/kome-tts/` and survives `gradlew clean`.

| Component | Source | License |
| --- | --- | --- |
| `mini.js`, 30 KB voice, upstream notices | [Kome-TTS 6025327](https://github.com/satoru-net/kome-tts/tree/6025327e574325dda3394d908d334de88925778c) | Apache-2.0, IPA dictionary notice |
| `kome.wasm` | [Browser demo](https://git.satoru.net/kome-tts/) version `69ac429c` | Apache-2.0 and dependency notices below |
| `chibi-yomi-int4.gguf` | [chibi-yomi d76d99c](https://huggingface.co/simulacra-inc/chibi-yomi/tree/d76d99c3c193db5bdd3086cb1723e80fb70749fd) | Apache-2.0 |
| lzma-rs in WebAssembly | [0.3.0](https://github.com/gendx/lzma-rs/tree/v0.3.0) | MIT |
| unicode-normalization in WebAssembly | [0.1.26](https://github.com/unicode-rs/unicode-normalization/tree/v0.1.26) | Apache-2.0 and Unicode-3.0 |

The demo URL may change in place. If a digest changes, review the upstream sources, dependencies and notices before updating the manifest. Rebuild and check that `assets/kome-tts/` in the APK contains the listed files plus Echo Muse's `index.html`. Keep the notices with the APK when redistributing it.
