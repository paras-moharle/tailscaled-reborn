// Host benchmark adapter for the same reader used by the module.
package main

import (
	"encoding/json"
	"os"
	"tailbridge/status/bridge"
)

func readStatus(path string) (bridge.Snapshot, error) { return bridge.ReadStatus(path) }
func main() {
	if len(os.Args) != 1 {
		os.Exit(2)
	}
	s, e := readStatus("/data/adb/tailscale/tailscaled.sock")
	if e != nil || json.NewEncoder(os.Stdout).Encode(s) != nil {
		os.Exit(1)
	}
}
