//go:build !windows

package daemonstop

// processImage looks nothing up: outside Windows the daemon is only asked to
// stop, so a daemon that does not answer is never ended directly.
func processImage(int) string { return "" }

// processIDs lists nothing: only Windows needs processes ended by path.
func processIDs() []int { return nil }

// processRunning reports no process outside Windows.
func processRunning(int) bool { return false }

// terminate ends nothing outside Windows.
func terminate(int) bool { return false }
