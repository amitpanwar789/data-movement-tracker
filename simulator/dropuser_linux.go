package main

import (
	"os"
	"syscall"
)

// dropRoot switches from root to the user who owns dir. On Linux a bind-mounted
// folder keeps its owner from the host, so files written as root could not be
// deleted by the person who started Docker. If root owns dir, we stay root.
func dropRoot(dir string) error {
	if os.Getuid() != 0 {
		return nil
	}
	info, err := os.Stat(dir)
	if err != nil {
		return err
	}
	owner := info.Sys().(*syscall.Stat_t)
	if owner.Uid == 0 {
		return nil
	}
	// The user must change last: without root we may no longer change the groups.
	if err := syscall.Setgroups(nil); err != nil {
		return err
	}
	if err := syscall.Setgid(int(owner.Gid)); err != nil {
		return err
	}
	return syscall.Setuid(int(owner.Uid))
}
