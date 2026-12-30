//go:build !linux && !darwin

package main

func disk(string) (used, total uint64, ok bool) { return 0, 0, false }
