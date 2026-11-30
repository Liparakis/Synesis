// Package bundlecheck validates an extracted Synesis bundle and runs its
// launcher for the version and doctor checks.
package bundlecheck

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"runtime"
	"strings"

	"synesis/bootstrap/internal/childproc"
	"synesis/bootstrap/internal/install/layout"
)

// versionMarker is the line prefix the bundled launcher's version command prints.
const versionMarker = "SYNESIS_VERSION="

// doctorMarker is the text the bundled launcher's doctor command prints.
const doctorMarker = "DOCTOR"

// windowsActivationHelper is the native helper a Windows bundle must carry in bin.
const windowsActivationHelper = "synesis-installer.exe"

// Validate checks that an extracted bundle has the expected shape
// and that its embedded launcher actually runs before it's ever activated.
func Validate(bundle string) error {
	if err := validateShape(bundle); err != nil {
		return err
	}
	return runBundleVersion(bundle)
}

// ValidateVersion validates the bundle and checks that its VERSION is expected.
func ValidateVersion(bundle, expected string) error {
	if err := Validate(bundle); err != nil {
		return err
	}
	data, err := os.ReadFile(filepath.Join(bundle, "VERSION"))
	if err != nil || strings.TrimSpace(string(data)) != expected {
		return errors.New("bundle VERSION does not match manifest")
	}
	return nil
}

// RunDoctor runs the bundle's own doctor command and checks its report.
func RunDoctor(bundle string) error {
	output, err := runBundleCommand(bundle, "doctor")
	if err != nil || !bytes.Contains(output, []byte(doctorMarker)) {
		return errors.New("bundled synesis doctor check failed")
	}
	return nil
}

// RunningRoot returns the validated bundle that contains the running installer.
func RunningRoot() (string, error) {
	return runningRoot(Validate)
}

// RunningRootShape is RunningRoot without starting the bundled launcher, which
// costs a runtime start. It is for a caller that only offers the bundle to an
// operation: install and repair validate the bundle in full before activating it.
func RunningRootShape() (string, error) {
	return runningRoot(validateShape)
}

// validateShape checks that the bundle holds the directories and launchers an
// installation needs, without running any of them.
func validateShape(bundle string) error {
	for _, relative := range []string{"bin", "runtime"} {
		info, err := os.Stat(filepath.Join(bundle, relative))
		if err != nil || !info.IsDir() {
			return fmt.Errorf("bundle missing %s", relative)
		}
	}
	if !regularFile(filepath.Join(bundle, "VERSION")) {
		return errors.New("bundle missing VERSION")
	}
	if !regularFile(filepath.Join(bundle, "bin", layout.LauncherName())) {
		return errors.New("bundle missing stable launcher")
	}
	if !regularFile(filepath.Join(bundle, "bin", layout.MCPLauncherName())) {
		return errors.New("bundle missing MCP launcher")
	}
	if runtime.GOOS == "windows" && !regularFile(filepath.Join(bundle, "bin", windowsActivationHelper)) {
		return errors.New("bundle missing native activation helper")
	}
	return nil
}

// regularFile reports whether path names an existing regular file.
func regularFile(path string) bool {
	info, err := os.Stat(path)
	return err == nil && info.Mode().IsRegular()
}

// runBundleVersion runs the bundle's version command and checks its report.
func runBundleVersion(bundle string) error {
	output, err := runBundleCommand(bundle, "version")
	if err != nil || !bytes.Contains(output, []byte(versionMarker)) {
		return errors.New("bundled synesis version check failed")
	}
	return nil
}

// runBundleCommand runs the bundle's stable launcher with args and returns its
// combined output.
func runBundleCommand(bundle string, args ...string) ([]byte, error) {
	process, err := childproc.Script(context.Background(), filepath.Join(bundle, "bin", layout.LauncherName()), args...)
	if err != nil {
		return nil, err
	}
	return process.CombinedOutput()
}

// runningRoot finds the bundle two directories above the running executable
// and checks it with validate.
func runningRoot(validate func(string) error) (string, error) {
	executable, err := os.Executable()
	if err != nil {
		return "", errors.New("unable to locate installer bundle")
	}
	executable, err = filepath.EvalSymlinks(executable)
	if err != nil {
		return "", errors.New("unable to resolve installer bundle")
	}
	bundle := filepath.Dir(filepath.Dir(executable))
	if err := validate(bundle); err != nil {
		return "", fmt.Errorf("installer is not inside a valid Synesis bundle: %w", err)
	}
	return bundle, nil
}
