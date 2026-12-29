//go:build !linux

package main

// dropRoot is only needed inside the Linux container.
func dropRoot(string) error { return nil }
