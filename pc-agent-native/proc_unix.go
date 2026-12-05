//go:build !windows

package main

import (
	"fmt"
	"os"
	"os/exec"
	"runtime"
	"syscall"
)

func configureHiddenCmd(cmd *exec.Cmd) {
	// No hidden console flag needed on Unix.
}

func attachParentConsoleIfCLI() {
	// Unix binaries always inherit stdio directly.
}

func startDetachedSelf(exe string, args []string, logFile string) (int, error) {
	cmd := exec.Command(exe, args...)
	cmd.SysProcAttr = &syscall.SysProcAttr{
		Setsid: true,
	}
	if devNull, err := os.OpenFile(os.DevNull, os.O_RDONLY, 0); err == nil {
		cmd.Stdin = devNull
		defer devNull.Close()
	}
	if logFile != "" {
		if f, err := openBoundedLogFile(logFile); err == nil {
			cmd.Stdout = f
			cmd.Stderr = f
			defer f.Close()
		}
	}
	if err := cmd.Start(); err != nil {
		return 0, err
	}
	pid := cmd.Process.Pid
	_ = cmd.Process.Release()
	return pid, nil
}

func isProcessAlive(pid int) bool {
	if pid <= 0 {
		return false
	}
	err := syscall.Kill(pid, 0)
	return err == nil || err == syscall.EPERM
}

func terminateProcessByPID(pid int) error {
	if pid <= 0 {
		return fmt.Errorf("无效 PID: %d", pid)
	}
	return syscall.Kill(pid, syscall.SIGTERM)
}

func isStandaloneDoubleClick() bool {
	return false
}

func setConsoleVisible(visible bool) {
	// No-op on Unix.
}

func openDirectoryInShell(dir string) {
	if dir == "" {
		return
	}
	_ = os.MkdirAll(dir, 0o700)
	if runtime.GOOS == "darwin" {
		_ = exec.Command("open", dir).Start()
	} else {
		_ = exec.Command("xdg-open", dir).Start()
	}
}

func openURLInBrowser(rawURL string) {
	if rawURL == "" {
		return
	}
	if runtime.GOOS == "darwin" {
		_ = exec.Command("open", rawURL).Start()
	} else {
		_ = exec.Command("xdg-open", rawURL).Start()
	}
}
