//go:build windows

package userpath

import (
	"errors"
	"fmt"
	"syscall"
	"unsafe"

	"golang.org/x/sys/windows/registry"
)

// environmentKey is the current user's environment key below HKEY_CURRENT_USER.
const environmentKey = `Environment`

// pathValue is the name of the user PATH value in environmentKey.
const pathValue = "Path"

// Registry value types the user PATH may have, as the rest of this package names them.
const (
	stringType       = "REG_SZ"
	expandStringType = "REG_EXPAND_SZ"
)

// Window-message parameters of the WM_SETTINGCHANGE broadcast.
const (
	hwndBroadcast                    = 0xffff
	wmSettingChange                  = 0x001a
	smtoAbortIfHung                  = 0x0002
	settingChangeTimeoutMilliseconds = 5000
)

// readWindowsUserPath is injectable so tests never read the real user PATH.
var readWindowsUserPath = readWindowsUserPathImpl

// writeWindowsUserPath is injectable so tests never change the real user PATH.
var writeWindowsUserPath = writeWindowsUserPathImpl

// notifyEnvironmentChanged is injectable so tests never broadcast to the desktop.
var notifyEnvironmentChanged = notifyEnvironmentChangedImpl

// readWindowsUserPathImpl returns the raw user PATH and its value type. A
// missing value reads as empty. Any other failure is an error: the caller
// writes back what it read, so guessing "empty" here would replace the user's
// PATH with one entry.
func readWindowsUserPathImpl() (string, string, error) {
	key, err := registry.OpenKey(registry.CURRENT_USER, environmentKey, registry.QUERY_VALUE)
	if errors.Is(err, registry.ErrNotExist) {
		return "", expandStringType, nil
	}
	if err != nil {
		return "", "", fmt.Errorf("open HKCU\\%s: %w", environmentKey, err)
	}
	defer key.Close()
	value, valueType, err := key.GetStringValue(pathValue)
	if errors.Is(err, registry.ErrNotExist) {
		return "", expandStringType, nil
	}
	if err != nil {
		return "", "", fmt.Errorf("read HKCU\\%s\\%s: %w", environmentKey, pathValue, err)
	}
	if valueType == registry.SZ {
		return value, stringType, nil
	}
	return value, expandStringType, nil
}

// writeWindowsUserPathImpl stores value as the user PATH, keeping a plain
// string type when that is what it was and an expandable one otherwise.
func writeWindowsUserPathImpl(value, valueType string) error {
	key, _, err := registry.CreateKey(registry.CURRENT_USER, environmentKey, registry.SET_VALUE)
	if err != nil {
		return fmt.Errorf("open HKCU\\%s for writing: %w", environmentKey, err)
	}
	defer key.Close()
	if valueType == stringType {
		return key.SetStringValue(pathValue, value)
	}
	return key.SetExpandStringValue(pathValue, value)
}

// notifyEnvironmentChangedImpl tells already-running Windows desktop processes
// that the user environment has changed so newly launched shells can observe
// the updated PATH without requiring Explorer to be restarted.
func notifyEnvironmentChangedImpl() {
	sendMessageTimeout := syscall.NewLazyDLL("user32.dll").NewProc("SendMessageTimeoutW")
	environment := syscall.StringToUTF16Ptr(environmentKey)
	_, _, _ = sendMessageTimeout.Call(
		uintptr(hwndBroadcast),
		uintptr(wmSettingChange),
		0,
		uintptr(unsafe.Pointer(environment)),
		uintptr(smtoAbortIfHung),
		settingChangeTimeoutMilliseconds,
		0,
	)
}
