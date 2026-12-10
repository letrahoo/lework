//go:build linux && !android

package pty

import (
	"fmt"
	"os"

	"golang.org/x/sys/unix"
)

func openPtyPair(cols, rows uint16) (ptm *os.File, pts *os.File, err error) {
	ptmFd, err := unix.Open("/dev/ptmx", unix.O_RDWR|unix.O_NOCTTY|unix.O_CLOEXEC, 0)
	if err != nil {
		return nil, nil, fmt.Errorf("open /dev/ptmx: %w", err)
	}
	cleanupMaster := true
	defer func() {
		if cleanupMaster {
			_ = unix.Close(ptmFd)
		}
	}()

	if err := unix.IoctlSetPointerInt(ptmFd, unix.TIOCSPTLCK, 0); err != nil {
		return nil, nil, fmt.Errorf("TIOCSPTLCK: %w", err)
	}
	ptyNum, err := unix.IoctlGetInt(ptmFd, unix.TIOCGPTN)
	if err != nil {
		return nil, nil, fmt.Errorf("TIOCGPTN: %w", err)
	}
	slaveName := fmt.Sprintf("/dev/pts/%d", ptyNum)

	ptsFd, err := unix.Open(slaveName, unix.O_RDWR|unix.O_NOCTTY|unix.O_CLOEXEC, 0)
	if err != nil {
		return nil, nil, fmt.Errorf("open slave %s: %w", slaveName, err)
	}

	if cols > 0 && rows > 0 {
		_ = unix.IoctlSetWinsize(ptsFd, unix.TIOCSWINSZ, &unix.Winsize{
			Row: rows,
			Col: cols,
		})
	}

	cleanupMaster = false
	return os.NewFile(uintptr(ptmFd), "/dev/ptmx"), os.NewFile(uintptr(ptsFd), slaveName), nil
}

func setPtyWinsize(ptm *os.File, cols, rows uint16) error {
	return unix.IoctlSetWinsize(int(ptm.Fd()), unix.TIOCSWINSZ, &unix.Winsize{
		Row: rows,
		Col: cols,
	})
}
