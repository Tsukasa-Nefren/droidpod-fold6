//go:build !linux

package main

import "time"

// suspended is only told on the phone (see suspend_linux.go).
func suspended() time.Duration { return 0 }

// sinceBoot only has to go on from one process to the next (see suspend_linux.go).
func sinceBoot() time.Duration { return time.Duration(time.Now().UnixNano()) }
