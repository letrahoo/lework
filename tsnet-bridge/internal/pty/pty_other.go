//go:build (!linux && !darwin) || android || ios

package pty

import (
	"errors"
	"os"
)

var errUnsupportedPlatform = errors.New("pty helper is only supported on darwin and linux hosts")

func openPtyPair(_, _ uint16) (*os.File, *os.File, error) {
	return nil, nil, errUnsupportedPlatform
}

func setPtyWinsize(_ *os.File, _, _ uint16) error {
	return errUnsupportedPlatform
}

func RunCLI(_ []string) int {
	_, _ = os.Stderr.WriteString("pty subcommand is unsupported on this platform\n")
	return 1
}
