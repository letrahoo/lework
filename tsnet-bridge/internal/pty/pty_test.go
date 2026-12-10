//go:build (darwin && !ios) || (linux && !android)

package pty

import (
	"bytes"
	"strings"
	"sync"
	"testing"
	"time"
)

func TestPtyStartInteractiveAndResize(t *testing.T) {
	sess, err := Start(
		[]string{"/bin/sh", "-c", "[ -t 0 ] && echo ISATTY_OK; stty size; read line; stty size; echo \"GOT:$line\""},
		t.TempDir(),
		[]string{"TERM=xterm-256color", "PATH=/usr/bin:/bin:/usr/sbin:/sbin"},
		112,
		34,
	)
	if err != nil {
		t.Fatalf("Start failed: %v", err)
	}
	defer sess.Terminate()

	var out bytes.Buffer
	var outMu sync.Mutex
	readDone := make(chan struct{})
	go func() {
		defer close(readDone)
		buf := make([]byte, 4096)
		for {
			n, rErr := sess.Master().Read(buf)
			if n > 0 {
				outMu.Lock()
				out.Write(buf[:n])
				outMu.Unlock()
			}
			if rErr != nil {
				return
			}
		}
	}()

	deadline := time.Now().Add(4 * time.Second)
	for time.Now().Before(deadline) {
		outMu.Lock()
		snap := out.String()
		outMu.Unlock()
		if strings.Contains(snap, "34 112") {
			break
		}
		time.Sleep(25 * time.Millisecond)
	}

	outMu.Lock()
	initialOut := out.String()
	outMu.Unlock()
	if !strings.Contains(initialOut, "ISATTY_OK") {
		t.Fatalf("expected fd 0 to be a controlling tty (isatty=true), got: %q", initialOut)
	}
	if !strings.Contains(initialOut, "34 112") {
		t.Fatalf("expected initial stty size '34 112' in output, got: %q", initialOut)
	}

	if err := sess.Resize(130, 42); err != nil {
		t.Fatalf("Resize failed: %v", err)
	}

	if _, err := sess.Master().Write([]byte("hello-lework\n")); err != nil {
		t.Fatalf("Write to pty master failed: %v", err)
	}

	code, err := sess.Wait()
	if err != nil {
		t.Fatalf("Wait returned error: %v", err)
	}
	if code != 0 {
		t.Fatalf("expected exit code 0, got %d", code)
	}
	sess.Terminate()
	<-readDone

	outMu.Lock()
	finalOut := out.String()
	outMu.Unlock()
	if !strings.Contains(finalOut, "42 130") {
		t.Fatalf("expected resized stty size '42 130' in pty output, got: %q", finalOut)
	}
	if !strings.Contains(finalOut, "GOT:hello-lework") {
		t.Fatalf("expected echoed input in pty output, got: %q", finalOut)
	}
}
