# Termux terminal emulator

The `termux-terminal-emulator` submodule pins Termux
[v0.118.1](https://github.com/termux/termux-app/tree/43317b78c920a48254f8846f5e14b5f873faa271/terminal-emulator).
This Gradle wrapper compiles the Java sources and uses the upstream `Android.mk` to build `libtermux.so`.
The link flags in `build.gradle.kts` set 16 KB ELF segment alignment for the packaged library.
See the [upstream license and exceptions](https://github.com/termux/termux-app/blob/43317b78c920a48254f8846f5e14b5f873faa271/LICENSE.md)
and the [Apache 2.0 license text](LICENSE-APACHE-2.0.txt) for the Android Terminal Emulator code.
