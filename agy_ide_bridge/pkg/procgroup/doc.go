// Package procgroup starts a child process in its own process group and ends the whole tree, the same way on every
// OS the bridge runs on: Unix (Linux, Android, macOS) uses a process group and signals, Windows a new process group,
// no console window and `taskkill /T`. HideConsole keeps console programs (agy, claude, git, rg…) from opening a
// window on Windows; it does nothing elsewhere. (Moved here from the VS Code extension's bridge copy.)
package procgroup
