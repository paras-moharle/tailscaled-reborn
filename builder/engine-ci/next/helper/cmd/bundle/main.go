// Report the compiled compatibility contract without including publisher tooling.
package main

import (
	"fmt"

	"tailbridge/status/update"
)

func main() { fmt.Println(update.Bundle) }
