package main

import (
	"os"

	"gemini-server/pkg/debrelocate"
)

func main() {
	args := os.Args[1:]
	if len(args) > 0 && args[0] == "relocate-debs" {
		args = args[1:]
	}
	os.Exit(debrelocate.RunCLI(args))
}
