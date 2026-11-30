// Package userpath adds the installation's bin directory to the user PATH, or
// removes it, and tells running desktop processes that the environment changed.
// Only the current user's PATH is touched: the HKCU environment on Windows and
// a marked block in ~/.profile elsewhere.
package userpath

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"strings"

	"synesis/bootstrap/internal/install/layout"
)

// Markers around the block this package owns in ~/.profile.
const (
	pathBegin = "# >>> Synesis PATH >>>"
	pathEnd   = "# <<< Synesis PATH <<<"
)

// windowsPathSeparator separates Windows PATH entries whatever the host is, so
// tests on any platform exercise the Windows merge.
const windowsPathSeparator = ";"

// profileName is the shell profile below the home directory that carries the PATH block.
const profileName = ".profile"

// defaultProfileMode is the mode of a profile this package creates.
const defaultProfileMode = os.FileMode(0o644)

// Update adds (install) or removes the installation's bin directory on the
// user PATH using the platform mechanism.
func Update(paths layout.Paths, install bool) error {
	if runtime.GOOS == "windows" {
		return updateWindowsUserPath(paths, install)
	}
	return updateUnixUserPath(paths, install)
}

// Contains reports whether the user PATH already holds the installation's bin directory.
func Contains(paths layout.Paths) bool {
	if runtime.GOOS == "windows" {
		value, _, err := readWindowsUserPath()
		return err == nil && pathContains(value, paths.Bin, true)
	}
	if pathContains(os.Getenv("PATH"), paths.Bin, false) {
		return true
	}
	home, err := os.UserHomeDir()
	if err != nil {
		return false
	}
	data, err := os.ReadFile(filepath.Join(home, profileName))
	return err == nil && strings.Contains(string(data), pathBegin)
}

// updateWindowsUserPath merges the bin directory into, or out of, the HKCU
// PATH, broadcasting the change only when the stored value changed.
func updateWindowsUserPath(paths layout.Paths, install bool) error {
	value, valueType, err := readWindowsUserPath()
	if err != nil {
		return err
	}
	merged := mergePath(value, paths.Bin, true, install)
	if merged != value {
		if err := writeWindowsUserPath(merged, valueType); err != nil {
			return err
		}
		notifyEnvironmentChanged()
	}
	os.Setenv("PATH", mergePath(os.Getenv("PATH"), paths.Bin, true, install))
	if install {
		fmt.Println("PATH_UPDATE=USER", "PATH_ENTRY="+paths.Bin, "NEW_TERMINAL_REQUIRED=true")
	}
	return nil
}

// updateUnixUserPath rewrites the marked block in ~/.profile: removed always,
// and added back on install unless the PATH already holds the bin directory.
func updateUnixUserPath(paths layout.Paths, install bool) error {
	home, err := os.UserHomeDir()
	if err != nil {
		return err
	}
	profile := filepath.Join(home, profileName)
	data, err := os.ReadFile(profile)
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return err
	}
	content := string(data)
	updated := removeManagedPathBlock(content)
	if install && !pathContains(os.Getenv("PATH"), paths.Bin, false) {
		if updated != "" && !strings.HasSuffix(updated, "\n") {
			updated += "\n"
		}
		updated += pathBegin + "\nexport PATH=\"$PATH:" + shellDoubleQuote(paths.Bin) + "\"\n" + pathEnd + "\n"
	}
	if updated != content {
		if err := writeUserFile(profile, []byte(updated)); err != nil {
			return err
		}
	}
	os.Setenv("PATH", mergePath(os.Getenv("PATH"), paths.Bin, false, install))
	if install {
		fmt.Println("PATH_UPDATE=USER_PROFILE", "PATH_ENTRY="+paths.Bin, "NEW_TERMINAL_REQUIRED=true")
	}
	return nil
}

// removeManagedPathBlock removes every block between the markers, and an
// unterminated block through the end of content.
func removeManagedPathBlock(content string) string {
	for {
		start := strings.Index(content, pathBegin)
		if start < 0 {
			return content
		}
		remainder := content[start:]
		end := strings.Index(remainder, pathEnd)
		if end < 0 {
			return content[:start]
		}
		end += len(pathEnd)
		if end < len(remainder) && remainder[end] == '\n' {
			end++
		}
		content = content[:start] + remainder[end:]
	}
}

// shellDoubleQuote escapes value for use inside a POSIX double-quoted string.
func shellDoubleQuote(value string) string {
	return strings.NewReplacer("\\", "\\\\", "\"", "\\\"", "$", "\\$", "`", "\\`").Replace(value)
}

// writeUserFile atomically replaces path with data, keeping its mode. The
// profile is the user's own file: a failed replacement leaves it untouched.
func writeUserFile(path string, data []byte) error {
	mode := defaultProfileMode
	if info, err := os.Stat(path); err == nil {
		mode = info.Mode().Perm()
	}
	temporary, err := os.CreateTemp(filepath.Dir(path), ".synesis-path-")
	if err != nil {
		return err
	}
	temporaryPath := temporary.Name()
	defer os.Remove(temporaryPath)
	if err := temporary.Chmod(mode); err != nil {
		temporary.Close()
		return err
	}
	if _, err := temporary.Write(data); err != nil {
		temporary.Close()
		return err
	}
	if err := temporary.Close(); err != nil {
		return err
	}
	return os.Rename(temporaryPath, path)
}

// mergePath adds entry to the PATH value once, or removes every copy of it,
// leaving every other entry and its order as it was.
func mergePath(value, entry string, windows, add bool) string {
	separator := pathSeparator(windows)
	entries := strings.Split(value, separator)
	result := make([]string, 0, len(entries)+1)
	found := false
	for _, candidate := range entries {
		if !pathEntriesEqual(candidate, entry, windows) {
			result = append(result, candidate)
			continue
		}
		if add && !found {
			result = append(result, candidate)
		}
		found = true
	}
	if add && !found {
		result = append(result, entry)
	}
	if !add && len(result) == 1 && result[0] == "" && value == "" {
		return ""
	}
	return strings.Join(result, separator)
}

// pathContains reports whether the PATH value holds entry.
func pathContains(value, entry string, windows bool) bool {
	for _, candidate := range strings.Split(value, pathSeparator(windows)) {
		if pathEntriesEqual(candidate, entry, windows) {
			return true
		}
	}
	return false
}

// pathSeparator is the PATH list separator for the Windows or the host form.
func pathSeparator(windows bool) string {
	if windows {
		return windowsPathSeparator
	}
	return string(os.PathListSeparator)
}

// pathEntriesEqual compares two PATH entries the way the platform resolves
// them: on Windows without regard to case, slash direction or a trailing
// separator.
func pathEntriesEqual(left, right string, windows bool) bool {
	left = strings.TrimSpace(left)
	right = strings.TrimSpace(right)
	if !windows {
		return filepath.Clean(left) == filepath.Clean(right)
	}
	left = strings.TrimRight(strings.ReplaceAll(left, "/", "\\"), "\\")
	right = strings.TrimRight(strings.ReplaceAll(right, "/", "\\"), "\\")
	return strings.EqualFold(left, right)
}
