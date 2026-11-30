//go:build !windows

// Package childproc holds how the installer starts console helpers.
package childproc

import (
	"context"
	"os/exec"
)

// Hide does nothing here: only Windows opens a console window for a child.
func Hide(*exec.Cmd) {}

// Script returns the command that runs the launcher with args. Outside Windows
// the launcher is an executable started directly, with no shell in between.
func Script(ctx context.Context, launcher string, args ...string) (*exec.Cmd, error) {
	return exec.CommandContext(ctx, launcher, args...), nil
}
