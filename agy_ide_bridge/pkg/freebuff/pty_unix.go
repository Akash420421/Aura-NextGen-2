//go:build unix

package freebuff

import (
	"fmt"
	"os"
	"os/exec"
	"syscall"

	"golang.org/x/sys/unix"
)

type ptyPair struct {
	master *os.File
	slave  *os.File
}

// openPTY opens a Linux/Android pseudo-terminal pair via /dev/ptmx without CGO.
func openPTY(cols, rows uint16) (*ptyPair, error) {
	if cols == 0 {
		cols = 120
	}
	if rows == 0 {
		rows = 40
	}
	mfd, err := unix.Open("/dev/ptmx", unix.O_RDWR|unix.O_NOCTTY|unix.O_CLOEXEC, 0)
	if err != nil {
		return nil, fmt.Errorf("open /dev/ptmx: %w", err)
	}
	cleanup := func(e error) (*ptyPair, error) {
		_ = unix.Close(mfd)
		return nil, e
	}
	if err := unix.IoctlSetPointerInt(mfd, unix.TIOCSPTLCK, 0); err != nil {
		return cleanup(fmt.Errorf("unlock ptmx: %w", err))
	}
	ptyNum, err := unix.IoctlGetInt(mfd, unix.TIOCGPTN)
	if err != nil {
		return cleanup(fmt.Errorf("TIOCGPTN: %w", err))
	}
	slavePath := fmt.Sprintf("/dev/pts/%d", ptyNum)
	sfd, err := unix.Open(slavePath, unix.O_RDWR|unix.O_NOCTTY|unix.O_CLOEXEC, 0)
	if err != nil {
		return cleanup(fmt.Errorf("open %s: %w", slavePath, err))
	}
	ws := &unix.Winsize{Row: rows, Col: cols}
	_ = unix.IoctlSetWinsize(sfd, unix.TIOCSWINSZ, ws)
	return &ptyPair{
		master: os.NewFile(uintptr(mfd), "/dev/ptmx"),
		slave:  os.NewFile(uintptr(sfd), slavePath),
	}, nil
}

func startInPTY(cmd *exec.Cmd, cols, rows uint16) (*os.File, error) {
	pair, err := openPTY(cols, rows)
	if err != nil {
		return nil, err
	}
	cmd.Stdin = pair.slave
	cmd.Stdout = pair.slave
	cmd.Stderr = pair.slave
	if cmd.SysProcAttr == nil {
		cmd.SysProcAttr = &syscall.SysProcAttr{}
	}
	cmd.SysProcAttr.Setsid = true
	cmd.SysProcAttr.Setctty = true
	cmd.SysProcAttr.Ctty = 0

	if err := cmd.Start(); err != nil {
		_ = pair.slave.Close()
		_ = pair.master.Close()
		return nil, err
	}
	// Parent closes slave fd; master stays open for I/O.
	_ = pair.slave.Close()
	return pair.master, nil
}
