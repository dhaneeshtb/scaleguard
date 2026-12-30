//go:build linux || darwin

package main

import "syscall"

// disk gives the space used and the size of the file system that holds path, in bytes.
func disk(path string) (used, total uint64, ok bool) {
	var st syscall.Statfs_t
	if syscall.Statfs(path, &st) != nil || st.Blocks == 0 {
		return 0, 0, false
	}
	total = st.Blocks * uint64(st.Bsize)
	return total - st.Bavail*uint64(st.Bsize), total, true
}
