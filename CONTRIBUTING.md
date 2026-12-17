# Contributing

```bash
./gradlew test          # inside a headless WebStorm
./gradlew runIde        # a WebStorm of its own with the plugin in it
./gradlew buildPlugin   # the installable zip, in build/distributions
./gradlew verifyPlugin  # JetBrains' compatibility check
```

The first run downloads WebStorm and a JDK, about 2 GB.

- `core/` is plain Kotlin without IDE classes: the API, the cache, the words and the route paths.
- `ide/` is everything that touches the editor.

It is a port of the [VS Code extension](https://github.com/nestjs/observe-vscode), and has to say the same of the same code. `src/test/resources/parity.json` is what that extension makes of a set of inputs, and the tests hold this plugin to it. With both repositories side by side, `scripts/parity.sh` writes it again.

On Apple Silicon, run Gradle on an Apple Silicon Java (`JAVA_HOME`). On an Intel one it downloads the Intel IDE, which runs many times slower. `-PlocalIde=/path/WebStorm.app` uses a copy you already have.
