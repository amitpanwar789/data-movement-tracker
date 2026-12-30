package main

import (
	"bytes"
	"context"
	"encoding/json/v2"
	"errors"
	"flag"
	"fmt"
	"io"
	"math/rand/v2"
	"net/http"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"
)

const loadHelp = `Puts a steady load on the running system. Watch it on the dashboard: http://localhost:3001

  simulator load s3 [flags]       uploads, downloads and copies, through the real connector
  simulator load prompts [flags]  AI prompts, through the real gateway
`

type loadOptions struct {
	rate      int // per second
	seconds   int
	pans      int
	words     int
	people    int
	hotFile   int // percent of the S3 events that concern one single file
	hotPerson int // percent of the S3 events by one single person
	parallel  int
	gateway   string
}

func loadCommand(ctx context.Context, args []string, open func() (*store, error), out io.Writer) error {
	var o loadOptions
	flags := flag.NewFlagSet("load", flag.ContinueOnError)
	flags.SetOutput(out)
	flags.Usage = func() { fmt.Fprint(out, loadHelp); flags.PrintDefaults() }
	flags.IntVar(&o.rate, "rate", 200, "events or prompts per second")
	flags.IntVar(&o.seconds, "seconds", 60, "how long")
	flags.IntVar(&o.pans, "pans", 4, "different PANs in each uploaded file or prompt; prompts with 5 or more are blocked")
	flags.IntVar(&o.words, "words", 0, "s3: words of text in each uploaded file. The processor compares files with about 60 words or more")
	flags.IntVar(&o.people, "people", 500, "s3: how many people act")
	flags.IntVar(&o.hotFile, "hot-file", 0, "s3: percent of the events that concern one single file")
	flags.IntVar(&o.hotPerson, "hot-person", 0, "s3: percent of the events by one single person")
	flags.IntVar(&o.parallel, "parallel", 200, "prompts: how many at the same time")
	flags.StringVar(&o.gateway, "gateway", "http://ai-gateway:8081", "prompts: address of the gateway")
	if len(args) == 0 || (args[0] != "s3" && args[0] != "prompts") {
		flags.Usage()
		return errors.New(`say what to load: "s3" or "prompts"`)
	}
	if err := flags.Parse(args[1:]); err != nil {
		return err
	}
	if o.rate < 1 || o.seconds < 1 || o.pans < 0 || o.words < 0 || o.people < 1 || o.parallel < 1 || o.hotFile < 0 || o.hotFile > 100 || o.hotPerson < 0 || o.hotPerson > 100 {
		return errors.New("a flag is out of range")
	}
	if args[0] == "prompts" {
		return loadPrompts(ctx, o, out)
	}
	s, err := open()
	if err != nil {
		return err
	}
	return loadS3(ctx, o, s, out)
}

// loadS3 writes one log file ten times a second, as CloudTrail also puts many
// records into one file. Of ten events, four are uploads, one is a copy and
// five are downloads.
func loadS3(ctx context.Context, o loadOptions, s *store, out io.Writer) error {
	const ticks = 10 // per second
	folder := fmt.Sprintf("load-%d", time.Now().Unix())
	hot := object{"prod-data", folder + "/hot.csv"}
	var files []object // the latest uploads, to download or copy
	sent, start := 0, time.Now()
	for tick := range o.seconds * ticks {
		if !waitUntil(ctx, start.Add(time.Duration(tick)*time.Second/ticks)) {
			break
		}
		n := o.rate*(tick+1)/ticks - o.rate*tick/ticks
		records := make([]record, n)
		var group errGroup
		at := time.Now().UTC()
		for i := range n {
			id := sent + i
			person := fmt.Sprintf("load-%d", rand.IntN(o.people))
			if rand.IntN(100) < o.hotPerson {
				person = "load-busy"
			}
			target := object{"team-data", fmt.Sprintf("%s/%d.csv", folder, id)}
			isHot := rand.IntN(100) < o.hotFile
			if isHot {
				target = hot
			}
			kind := id % 10
			if len(files) == 0 {
				kind = 0 // nothing to download yet
			}
			if kind < 5 { // a new version
				version := fmt.Sprintf("v%d-%d", at.UnixMilli(), id)
				name, source := "PutObject", object{}
				if kind == 4 {
					name, source = "CopyObject", files[rand.IntN(len(files))]
				}
				rec := newRecord(name, person, target, at)
				rec.ResponseElements = &responseElements{VersionID: version}
				if kind == 4 {
					rec.RequestParameters.CopySource = source.Bucket + "/" + source.Key
				}
				records[i] = rec
				group.run(func() error {
					dir := filepath.Join(s.objects, target.Bucket, filepath.FromSlash(target.Key))
					if err := makeDirs(s.objects, target); err != nil {
						return err
					}
					return writeFile(dir, version, append(toCSV(addPANs(nil, o.pans)), makeText(o.words)...))
				})
				files = append(files, target)
				continue
			}
			source := files[rand.IntN(len(files))]
			if isHot {
				source = hot
			}
			records[i] = newRecord("GetObject", person, source, at)
		}
		if err := group.wait(); err != nil {
			return err
		}
		if len(files) > 10_000 {
			files = slices.Clone(files[len(files)-5_000:])
		}
		data, err := json.Marshal(map[string][]record{"Records": records})
		if err != nil {
			return err
		}
		if n > 0 {
			if err := writeFile(s.inbox, fmt.Sprintf("%d-load.json", time.Now().UnixNano()), data); err != nil {
				return err
			}
		}
		sent += n
		if (tick+1)%(5*ticks) == 0 {
			fmt.Fprintf(out, "%4.0f s: %d events written, %.0f per second\n", time.Since(start).Seconds(), sent, float64(sent)/time.Since(start).Seconds())
		}
	}
	fmt.Fprintf(out, "done: %d events in %.1f s. The system may still be working on them\n", sent, time.Since(start).Seconds())
	return nil
}

// loadPrompts starts prompts at the given rate, whether or not the earlier ones
// are answered, as real users would. Only "parallel" limits them.
func loadPrompts(ctx context.Context, o loadOptions, out io.Writer) error {
	client := &http.Client{Timeout: 70 * time.Second, Transport: &http.Transport{MaxIdleConnsPerHost: o.parallel}}
	free := make(chan bool, o.parallel)
	var (
		mu       sync.Mutex
		outcomes = map[string]int{}
		times    []time.Duration
		group    sync.WaitGroup
	)
	start, sent := time.Now(), 0
	for i := range o.rate * o.seconds {
		if !waitUntil(ctx, start.Add(time.Duration(i)*time.Second/time.Duration(o.rate))) {
			break
		}
		free <- true
		sent++
		group.Go(func() {
			defer func() { <-free }()
			began := time.Now()
			outcome := sendPrompt(ctx, client, o)
			mu.Lock()
			defer mu.Unlock()
			outcomes[outcome]++
			times = append(times, time.Since(began))
		})
	}
	group.Wait()
	elapsed := time.Since(start).Seconds()
	fmt.Fprintf(out, "done: %d prompts in %.1f s, %.0f per second\n", sent, elapsed, float64(sent)/elapsed)
	for outcome, n := range outcomes {
		fmt.Fprintf(out, "  %-12s %d\n", outcome, n)
	}
	if len(times) > 0 {
		slices.Sort(times)
		at := func(share float64) time.Duration {
			return times[int(share*float64(len(times)-1))].Round(100 * time.Microsecond)
		}
		fmt.Fprintf(out, "  half were faster than %v, 95%% than %v, 99%% than %v, slowest %v\n", at(.5), at(.95), at(.99), at(1))
	}
	return nil
}

func sendPrompt(ctx context.Context, client *http.Client, o loadOptions) string {
	text := "Summarise these customers: " + strings.Join(addPANs(nil, o.pans), ", ")
	body, err := json.Marshal(map[string]any{"model": "demo-model", "messages": []map[string]string{{"role": "user", "content": text}}})
	if err != nil {
		return "error"
	}
	req, err := http.NewRequestWithContext(ctx, "POST", o.gateway+"/v1/chat/completions", bytes.NewReader(body))
	if err != nil {
		return "error"
	}
	req.Header.Set("Authorization", "Bearer demo-key-yash")
	resp, err := client.Do(req)
	if err != nil {
		return "no answer"
	}
	defer resp.Body.Close()
	io.Copy(io.Discard, resp.Body)
	return fmt.Sprintf("status %d", resp.StatusCode)
}

// waitUntil returns false if ctx was cancelled.
func waitUntil(ctx context.Context, t time.Time) bool {
	select {
	case <-ctx.Done():
		return false
	case <-time.After(time.Until(t)):
		return true
	}
}

// errGroup runs functions in parallel and keeps the first error.
type errGroup struct {
	group sync.WaitGroup
	once  sync.Once
	err   error
}

func (g *errGroup) run(f func() error) {
	g.group.Go(func() {
		if err := f(); err != nil {
			g.once.Do(func() { g.err = err })
		}
	})
}

func (g *errGroup) wait() error {
	g.group.Wait()
	return g.err
}
