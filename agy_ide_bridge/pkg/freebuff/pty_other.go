//go:build !unix

package freebuff

import (
	"errors"
	"os"
	"os/exec"
)

func startInPTY(cmd *exec.Cmd, cols, rows uint16) (*os.File, error) {
	return nil, errors.New("freebuff PTY is only supported on Unix/Android")
}
