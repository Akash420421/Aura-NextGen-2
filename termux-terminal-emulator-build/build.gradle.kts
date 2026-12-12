plugins {
    alias(libs.plugins.android.library)
}

private val terminalSources = rootProject.file("termux-terminal-emulator/terminal-emulator/src/main")
private val terminalMakefile = terminalSources.resolve("jni/Android.mk")
check(terminalMakefile.isFile) {
    "Termux terminal sources are missing. Run git submodule update --init termux-terminal-emulator."
}

android {
    namespace = "com.termux.terminal"
    compileSdk = 37
    ndkVersion = libs.versions.androidNdk.get()

    defaultConfig {
        minSdk = 24
        ndk {
            // The app's ABI filters select which of these go into each APK.
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
        }
        externalNativeBuild {
            ndkBuild {
                cFlags += listOf("-std=c11", "-Wall", "-Wextra", "-Werror", "-Os", "-fno-stack-protector")
                // ELF segment alignment is required separately from the APK's ZIP alignment.
                arguments += "APP_LDFLAGS=-Wl,--gc-sections -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384"
            }
        }
    }

    sourceSets {
        named("main") {
            java.srcDir(terminalSources.resolve("java"))
        }
    }

    externalNativeBuild {
        ndkBuild {
            path = terminalMakefile
        }
    }
}
