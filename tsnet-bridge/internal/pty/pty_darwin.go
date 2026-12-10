//go:build darwin && !ios

package pty

import (
	"bytes"
	"fmt"
	"os"
	"unsafe"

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

	if _, _, errno := unix.Syscall(unix.SYS_IOCTL, uintptr(ptmFd), uintptr(unix.TIOCPTYGRANT), 0); errno != 0 {
		return nil, nil, fmt.Errorf("TIOCPTYGRANT: %w", errno)
	}
	if _, _, errno := unix.Syscall(unix.SYS_IOCTL, uintptr(ptmFd), uintptr(unix.TIOCPTYUNLK), 0); errno != 0 {
		return nil, nil, fmt.Errorf("TIOCPTYUNLK: %w", errno)
	}

	var nameBuf [128]byte
	if _, _, errno := unix.Syscall(
		unix.SYS_IOCTL,
		uintptr(ptmFd),
		uintptr(unix.TIOCPTYGNAME),
		uintptr(unsafe.Pointer(&nameBuf[0])),
	); errno != 0 {
		return nil, nil, fmt.Errorf("TIOCPTYGNAME: %w", errno)
	}
	nulIdx := bytes.IndexByte(nameBuf[:], 0)
	if nulIdx <= 0 {
		return nil, nil, fmt.Errorf("invalid slave tty name from TIOCPTYGNAME")
	}
	slaveName := string(nameBuf[:nulIdx])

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
