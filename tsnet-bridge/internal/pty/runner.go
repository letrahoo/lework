//go:build (darwin && !ios) || (linux && !android)

package pty

import (
	"bufio"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"os/exec"
	"os/signal"
	"sync"
	"syscall"
)

type controlMessage struct {
	Type string `json:"type"`
	Cols int    `json:"cols"`
	Rows int    `json:"rows"`
}

// Session wraps a live POSIX PTY master and its attached child process group.
type Session struct {
	ptm    *os.File
	cmd    *exec.Cmd
	mu     sync.Mutex
	closed bool
}

// Start spawns command[0] with command[1:] inside a fresh controlling PTY of size cols x rows.
func Start(command []string, cwd string, env []string, cols, rows uint16) (*Session, error) {
	if len(command) == 0 || command[0] == "" {
		return nil, errors.New("pty command is empty")
	}
	if cols == 0 {
		cols = 100
	}
	if rows == 0 {
		rows = 28
	}
	ptm, pts, err := openPtyPair(cols, rows)
	if err != nil {
		return nil, err
	}

	cmd := exec.Command(command[0], command[1:]...)
	if cwd != "" {
		cmd.Dir = cwd
	}
	if len(env) > 0 {
		cmd.Env = env
	}
	cmd.Stdin = pts
	cmd.Stdout = pts
	cmd.Stderr = pts
	cmd.SysProcAttr = &syscall.SysProcAttr{
		Setsid:  true,
		Setctty: true,
		Ctty:    0,
	}

	if err := cmd.Start(); err != nil {
		_ = pts.Close()
		_ = ptm.Close()
		return nil, fmt.Errorf("start pty child %q: %w", command[0], err)
	}
	// Parent must release slave fd immediately so master reads EOF/EIO once child exits.
	_ = pts.Close()

	return &Session{
		ptm: ptm,
		cmd: cmd,
	}, nil
}

func (s *Session) Master() *os.File {
	return s.ptm
}

func (s *Session) Resize(cols, rows uint16) error {
	if cols == 0 || rows == 0 {
		return nil
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.closed {
		return errors.New("pty closed")
	}
	err := setPtyWinsize(s.ptm, cols, rows)
	if s.cmd.Process != nil && s.cmd.Process.Pid > 0 {
		_ = syscall.Kill(-s.cmd.Process.Pid, syscall.SIGWINCH)
	}
	return err
}

func (s *Session) Wait() (int, error) {
	err := s.cmd.Wait()
	if err == nil {
		return 0, nil
	}
	var exitErr *exec.ExitError
	if errors.As(err, &exitErr) {
		if ws, ok := exitErr.Sys().(syscall.WaitStatus); ok {
			if ws.Signaled() {
				return 128 + int(ws.Signal()), nil
			}
			return ws.ExitStatus(), nil
		}
		return exitErr.ExitCode(), nil
	}
	return 1, err
}

func (s *Session) Terminate() {
	s.mu.Lock()
	alreadyClosed := s.closed
	s.closed = true
	s.mu.Unlock()

	if !alreadyClosed {
		if s.cmd.Process != nil && s.cmd.Process.Pid > 0 {
			_ = syscall.Kill(-s.cmd.Process.Pid, syscall.SIGHUP)
		}
		_ = s.ptm.Close()
	}
}

// RunCLI implements `lework-tsnet pty --cwd <dir> --cols <n> --rows <n> -- <prog> [args...]`.
// fd 0 (stdin)  -> raw PTY input
// fd 1 (stdout) -> raw PTY output
// fd 3 (optional pipe) -> newline-delimited JSON control messages: `{"type":"resize","cols":120,"rows":36}`
func RunCLI(args []string) int {
	fs := flag.NewFlagSet("pty", flag.ContinueOnError)
	fs.SetOutput(os.Stderr)
	cwd := fs.String("cwd", "", "Working directory for PTY child")
	cols := fs.Int("cols", 100, "Initial terminal columns")
	rows := fs.Int("rows", 28, "Initial terminal rows")
	if err := fs.Parse(args); err != nil {
		return 2
	}
	cmdArgs := fs.Args()
	if len(cmdArgs) == 0 {
		fmt.Fprintln(os.Stderr, "lework-tsnet pty: missing command after flags")
		return 2
	}

	safeCols := uint16(100)
	if *cols >= 10 && *cols <= 500 {
		safeCols = uint16(*cols)
	}
	safeRows := uint16(28)
	if *rows >= 4 && *rows <= 300 {
		safeRows = uint16(*rows)
	}

	sess, err := Start(cmdArgs, *cwd, os.Environ(), safeCols, safeRows)
	if err != nil {
		fmt.Fprintf(os.Stderr, "lework-tsnet pty failed: %v\n", err)
		return 1
	}
	defer sess.Terminate()

	// Optional fd 3 resize control pipe
	if ctlFile := probeControlPipe(3); ctlFile != nil {
		go func() {
			defer ctlFile.Close()
			scanner := bufio.NewScanner(ctlFile)
			for scanner.Scan() {
				var msg controlMessage
				if err := json.Unmarshal(scanner.Bytes(), &msg); err != nil {
					continue
				}
				if (msg.Type == "" || msg.Type == "resize") && msg.Cols >= 10 && msg.Cols <= 500 && msg.Rows >= 4 && msg.Rows <= 300 {
					_ = sess.Resize(uint16(msg.Cols), uint16(msg.Rows))
				}
			}
		}()
	}

	sigCh := make(chan os.Signal, 2)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM, syscall.SIGHUP)
	go func() {
		<-sigCh
		sess.Terminate()
	}()

	// stdin -> PTY master
	go func() {
		_, _ = io.Copy(sess.Master(), os.Stdin)
		sess.Terminate()
	}()

	// PTY master -> stdout
	outputDone := make(chan struct{})
	go func() {
		defer close(outputDone)
		buf := make([]byte, 32*1024)
		for {
			n, rErr := sess.Master().Read(buf)
			if n > 0 {
				if _, wErr := os.Stdout.Write(buf[:n]); wErr != nil {
					return
				}
			}
			if rErr != nil {
				return
			}
		}
	}()

	exitCode, _ := sess.Wait()
	sess.Terminate()
	<-outputDone
	return exitCode
}

func probeControlPipe(fd uintptr) *os.File {
	var st syscall.Stat_t
	if err := syscall.Fstat(int(fd), &st); err != nil {
		return nil
	}
	return os.NewFile(fd, "pty-ctl")
}
