module github.com/DigitalPals/link/server/callsvc

go 1.26.0

toolchain go1.27.2

require (
	github.com/DigitalPals/link/server/sms v0.0.0
	github.com/libp2p/zeroconf/v2 v2.2.0
	golang.org/x/crypto v0.62.0
)

require (
	github.com/miekg/dns v1.1.74 // indirect
	golang.org/x/net v0.65.0 // indirect
	golang.org/x/sys v0.51.0 // indirect
)

replace github.com/DigitalPals/link/server/sms => ../sms
