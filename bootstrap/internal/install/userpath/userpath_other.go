//go:build !windows

package userpath

import "os"

// readWindowsUserPath stands in for the Windows registry read: outside Windows
// the user PATH is the process environment.
var readWindowsUserPath = func() (string, string, error) { return os.Getenv("PATH"), "", nil }

// writeWindowsUserPath is never reached outside Windows, where the profile file
// carries the PATH entry instead.
var writeWindowsUserPath = func(string, string) error { return nil }

// notifyEnvironmentChanged does nothing: only Windows broadcasts environment changes.
var notifyEnvironmentChanged = func() {}
