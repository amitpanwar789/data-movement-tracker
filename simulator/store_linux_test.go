package main

import (
	"io/fs"
	"path/filepath"
	"syscall"
	"testing"
)

// The other services run as another user, so a strict umask must not matter.
func TestFilesAreReadableByOthers(t *testing.T) {
	s := newSim(t)
	defer syscall.Umask(syscall.Umask(0o077))
	s.upload("play-a1/a.csv", "1")
	for _, root := range []string{s.objects, s.inbox} {
		err := filepath.WalkDir(root, func(path string, d fs.DirEntry, err error) error {
			if err != nil || path == root {
				return err
			}
			info, err := d.Info()
			if err != nil {
				return err
			}
			want := fs.FileMode(0o644)
			if d.IsDir() {
				want = 0o755
			}
			if info.Mode().Perm() != want {
				t.Errorf("%s has mode %s, want %s", path, info.Mode().Perm(), want)
			}
			return nil
		})
		if err != nil {
			t.Fatal(err)
		}
	}
}
