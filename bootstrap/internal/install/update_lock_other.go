//go:build !windows

package install

import (
	"errors"
	"os"
	"syscall"
)

// lockGuard opens path and takes an exclusive flock on it, waiting while
// another process holds it. The system drops the lock when the holder exits,
// so a crash never leaves it held. The returned function releases it.
func lockGuard(path string) (func(), error) {
	file, err := os.OpenFile(path, os.O_RDWR|os.O_CREATE, 0o600)
	if err != nil {
		return nil, err
	}
	if err := syscall.Flock(int(file.Fd()), syscall.LOCK_EX); err != nil {
		file.Close()
		return nil, err
	}
	return func() { _ = file.Close() }, nil
}

// lockOwnerRunning reports whether process pid may still run. Only a process
// the system reports as absent counts as gone: one this user may not signal
// could still hold the lock.
func lockOwnerRunning(pid int) bool {
	err := syscall.Kill(pid, 0)
	return err == nil || !errors.Is(err, syscall.ESRCH)
}
