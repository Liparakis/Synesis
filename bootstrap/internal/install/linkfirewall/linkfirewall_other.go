//go:build !windows

package linkfirewall

import (
	"errors"
	"os/exec"
)

// hide does nothing: only Windows opens a console window for a child.
func hide(*exec.Cmd) {}

// Allow is Windows-only: other platforms have no rule this installer owns.
func Allow(string) error {
	return errors.New("the Synesis Link firewall rule exists only on Windows")
}

// Remove has nothing to remove off Windows.
func Remove() error { return nil }
