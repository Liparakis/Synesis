//go:build windows

package install

import (
	"errors"
	"os"

	"golang.org/x/sys/windows"
)

// lockGuard opens path and takes an exclusive lock on it, waiting while
// another process holds it. Windows drops the lock when the holder exits, so a
// crash never leaves it held. The returned function releases it.
func lockGuard(path string) (func(), error) {
	file, err := os.OpenFile(path, os.O_RDWR|os.O_CREATE, 0o600)
	if err != nil {
		return nil, err
	}
	if err := windows.LockFileEx(windows.Handle(file.Fd()), windows.LOCKFILE_EXCLUSIVE_LOCK, 0, 1, 0, new(windows.Overlapped)); err != nil {
		file.Close()
		return nil, err
	}
	return func() { _ = file.Close() }, nil
}

// lockOwnerRunning reports whether process pid may still run. Only a process
// identifier the system no longer knows, or a process that has exited, counts
// as gone: a process this user may not open could still hold the lock.
func lockOwnerRunning(pid int) bool {
	handle, err := windows.OpenProcess(windows.SYNCHRONIZE, false, uint32(pid))
	if errors.Is(err, windows.ERROR_INVALID_PARAMETER) {
		return false
	}
	if err != nil {
		return true
	}
	defer windows.CloseHandle(handle)
	event, err := windows.WaitForSingleObject(handle, 0)
	return err != nil || event != windows.WAIT_OBJECT_0
}
