//go:build !windows

package main

import "fmt"

// main reports that the folder picker exists only on Windows.
func main() {
	fmt.Println("Windows Explorer folder picker is supported only on Windows")
}
