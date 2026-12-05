//go:build !windows

package main

import (
	"fmt"
	"os/exec"
	"runtime"
	"strings"
)

// TrayController provides desktop notification integration on macOS and Linux
// without requiring CGO, keeping cross-compilation 100% pure Go.
type TrayController struct {
	agent *DesktopAgent
}

func startSystemTray(agent *DesktopAgent, consoleVisible bool, onQuit func()) *TrayController {
	return &TrayController{agent: agent}
}

func (t *TrayController) Active() bool {
	return false
}

func (t *TrayController) Refresh() {}

func (t *TrayController) Notify(title, body string) {
	if title == "" && body == "" {
		return
	}
	go sendDesktopNotification(title, body)
}

func (t *TrayController) Stop() {}

func sendNonWinOrNoopNotify(title, body string) {
	if title == "" && body == "" {
		return
	}
	go sendDesktopNotification(title, body)
}

func sendDesktopNotification(title, body string) {
	safeTitle := strings.ReplaceAll(strings.ReplaceAll(title, `"`, `'`), "\n", " ")
	safeBody := strings.ReplaceAll(strings.ReplaceAll(body, `"`, `'`), "\n", " ")
	switch runtime.GOOS {
	case "darwin":
		script := fmt.Sprintf(`display notification "%s" with title "%s"`, safeBody, safeTitle)
		_ = exec.Command("osascript", "-e", script).Run()
	case "linux":
		if p, err := exec.LookPath("notify-send"); err == nil && p != "" {
			_ = exec.Command(p, "-a", "Solbraid Desktop Agent", safeTitle, safeBody).Run()
		}
	}
}
