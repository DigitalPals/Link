package gateway

import (
	"syscall"
	"time"
	"unsafe"
)

// BootTime returns Linux CLOCK_BOOTTIME (monotonic elapsed time including suspend).
// Go's ordinary monotonic clock stops during suspend. Link runs on Linux.
func BootTime() time.Duration {
	const clockBoottime = 7
	var ts syscall.Timespec
	if _, _, errno := syscall.Syscall(syscall.SYS_CLOCK_GETTIME, clockBoottime, uintptr(unsafe.Pointer(&ts)), 0); errno != 0 {
		panic("gateway elapsed clock unavailable")
	}
	return time.Duration(ts.Nano())
}

func bootTime() time.Duration { return BootTime() }
