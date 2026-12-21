package bridge

import (
	"bufio"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"math"
	"net/http"
	"time"
)

// Watch without pulling. Only the receiver's normal collision-safe sweep
// may publish a delivery. Notifications never contain names or paths.
func receiveEvents(path string, out io.Writer) error {
	ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, "GET", local+"watch-ipn-bus?mask=0", nil)
	if err != nil {
		return err
	}
	client := socketClient(path)
	client.Timeout = 0
	res, err := client.Do(req)
	if err != nil {
		return err
	}
	defer res.Body.Close()
	if res.StatusCode != 200 {
		return errUnsafe
	}
	err = scanIncoming(res.Body, out)
	if ctx.Err() != nil {
		return nil
	}
	return err
}

func scanIncoming(input io.Reader, out io.Writer) error {
	scanner := bufio.NewScanner(input)
	scanner.Buffer(make([]byte, 4096), limit)
	var last time.Time
	for scanner.Scan() {
		var notice struct {
			FilesWaiting  *struct{}
			IncomingFiles []struct {
				Received, DeclaredSize int64
				Done                   bool
			}
		}
		if json.Unmarshal(scanner.Bytes(), &notice) != nil {
			return errUnsafe
		}
		if notice.FilesWaiting != nil {
			return nil
		}
		if notice.IncomingFiles == nil {
			continue
		}
		if len(notice.IncomingFiles) == 0 {
			return nil
		}
		var total, received int64
		unknown := false
		for _, f := range notice.IncomingFiles {
			if f.Done {
				return nil
			}
			if f.Received < 0 || f.Received > math.MaxInt64-received {
				return errUnsafe
			}
			received += f.Received
			if f.DeclaredSize < 0 {
				unknown = true
				continue
			}
			if f.DeclaredSize > math.MaxInt64-total {
				return errUnsafe
			}
			total += f.DeclaredSize
		}
		if time.Since(last) < time.Second {
			continue
		}
		if unknown {
			total = -1
		}
		if _, e := fmt.Fprintln(out, len(notice.IncomingFiles), received, total); e != nil {
			return e
		}
		last = time.Now()
	}
	return io.ErrUnexpectedEOF
}
