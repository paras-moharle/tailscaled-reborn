// Command verifyseed emits public bootstrap metadata only after validation.
package main

import (
	"context"
	"encoding/json"
	"os"
	"time"

	"tailbridge/status/update"
)

func main() {
	if len(os.Args) != 4 {
		os.Exit(2)
	}
	root, e := os.ReadFile(os.Args[1])
	if e != nil {
		os.Exit(1)
	}
	engine, e := os.ReadFile(os.Args[2])
	if e != nil {
		os.Exit(1)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Minute)
	defer cancel()
	floor, e := update.VerifySeed(ctx, root, engine, os.Args[3])
	if e != nil || json.NewEncoder(os.Stdout).Encode(floor) != nil {
		os.Exit(1)
	}
}
