package main

import (
	"encoding/json/v2"
	"errors"
	"fmt"
	"io/fs"
	"log/slog"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"
)

var errNotFound = errors.New("not found")

// badInput is an error that the caller can fix; its text is shown to them.
type badInput string

func (e badInput) Error() string { return string(e) }

type object struct {
	Bucket string `json:"bucket"`
	Key    string `json:"key"`
}

// step is what every action returns.
type step struct {
	EventID   string `json:"event_id"`
	Delivered bool   `json:"delivered"`
	Record    record `json:"record"`
}

// store writes file versions and logs. The files are the only state, except
// for logs being held back, which are lost on a restart.
type store struct {
	inbox, objects string

	mu   sync.Mutex // one action at a time, so times, versions and logs stay in order
	last time.Time
	held map[string]record // by event ID
}

func newStore(inbox, objects string) *store {
	return &store{inbox: inbox, objects: objects, held: map[string]record{}}
}

func (s *store) upload(person string, target object, count int) (step, error) {
	return s.uploadContent(person, target, toCSV(addPANs(nil, count)))
}

func (s *store) uploadContent(person string, target object, content []byte) (step, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.put("PutObject", person, target, content, nil)
}

func (s *store) copy(person string, source, target object) (step, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	content, err := s.newest(source)
	if err != nil {
		return step{}, err
	}
	return s.put("CopyObject", person, target, content, &source)
}

func (s *store) edit(person string, source, target object, keep, add int) (step, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	content, err := s.newest(source)
	if err != nil {
		return step{}, err
	}
	values := fromCSV(content)
	if keep > len(values) {
		return step{}, badInput(fmt.Sprintf("keep is %d but the file has only %d values", keep, len(values)))
	}
	return s.put("PutObject", person, target, toCSV(addPANs(values[:keep], add)), nil)
}

func (s *store) read(person string, source object, hold bool) (step, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if _, err := s.newest(source); err != nil {
		return step{}, err
	}
	rec := newRecord("GetObject", person, source, s.now())
	if hold {
		s.held[eventID(rec)] = rec
		return s.done(rec, false), nil
	}
	return s.deliver(rec)
}

func (s *store) release(id string) (step, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rec, ok := s.held[id]
	if !ok {
		return step{}, errNotFound
	}
	result, err := s.deliver(rec)
	if err == nil {
		delete(s.held, id)
	}
	return result, err
}

// put saves a new version of target and then delivers its log. The content
// comes first because the processor opens the file as soon as it sees the log.
func (s *store) put(eventName, person string, target object, content []byte, source *object) (step, error) {
	at := s.now()
	// The version ID is the time, always 13 digits, so the newest version sorts last.
	version := fmt.Sprintf("v%d", at.UnixMilli())
	if err := makeDirs(s.objects, target); err != nil {
		return step{}, err
	}
	dir := filepath.Join(s.objects, target.Bucket, filepath.FromSlash(target.Key))
	if err := writeFile(dir, version, content); err != nil {
		return step{}, err
	}

	rec := newRecord(eventName, person, target, at)
	rec.ResponseElements = &responseElements{VersionID: version}
	if source != nil {
		// AWS URL-encodes this, but keys here have no characters that need it.
		rec.RequestParameters.CopySource = source.Bucket + "/" + source.Key
	}
	return s.deliver(rec)
}

// deliver writes one log file to the inbox. The connector reads files in name
// order, so the name starts with the time of delivery, not of the event.
func (s *store) deliver(rec record) (step, error) {
	data, err := json.Marshal(map[string][]record{"Records": {rec}})
	if err != nil {
		return step{}, err
	}
	name := fmt.Sprintf("%d-%s.json", s.now().UnixNano(), rec.EventID)
	if err := writeFile(s.inbox, name, data); err != nil {
		return step{}, err
	}
	return s.done(rec, true), nil
}

func (s *store) done(rec record, delivered bool) step {
	slog.Info("step done", "event_id", eventID(rec), "event_name", rec.EventName,
		"bucket", rec.RequestParameters.BucketName, "key", rec.RequestParameters.Key, "delivered", delivered)
	return step{EventID: eventID(rec), Delivered: delivered, Record: rec}
}

// newest returns the content of the latest version of o.
func (s *store) newest(o object) ([]byte, error) {
	dir := filepath.Join(s.objects, o.Bucket, filepath.FromSlash(o.Key))
	entries, err := os.ReadDir(dir) // sorted by name, so by time
	if err != nil && !errors.Is(err, fs.ErrNotExist) {
		return nil, err
	}
	for _, entry := range slices.Backward(entries) {
		if !strings.HasSuffix(entry.Name(), ".tmp") {
			return os.ReadFile(filepath.Join(dir, entry.Name()))
		}
	}
	return nil, errNotFound
}

// now returns the current time in whole milliseconds, but always later than
// the time it returned before. The caller must hold s.mu.
func (s *store) now() time.Time {
	t := time.Now().UTC().Truncate(time.Millisecond)
	if !t.After(s.last) {
		t = s.last.Add(time.Millisecond)
	}
	s.last = t
	return t
}

// eventID is the ID the s3-connector will give this record.
func eventID(rec record) string { return "s3:" + rec.EventID }

// makeDir and writeFile set the permissions again after creating something,
// because the umask may have removed some. The other services run as another
// user and must be able to read it.
func makeDir(dir string) error {
	err := os.Mkdir(dir, 0o755)
	if errors.Is(err, fs.ErrExist) {
		return nil
	}
	if err != nil {
		return err
	}
	_ = os.Chmod(dir, 0o755) // only needed under a strict umask, and some mounted folders refuse it
	return nil
}

// makeDirs creates the folder that holds the versions of o.
func makeDirs(root string, o object) error {
	dir := root
	for part := range strings.SplitSeq(o.Bucket+"/"+o.Key, "/") {
		dir = filepath.Join(dir, part)
		if err := makeDir(dir); err != nil {
			return err
		}
	}
	return nil
}

// writeFile uses a temporary name first, so that nobody sees half a file.
func writeFile(dir, name string, data []byte) error {
	tmp := filepath.Join(dir, name+".tmp")
	defer os.Remove(tmp) // does nothing once the file is renamed
	if err := os.WriteFile(tmp, data, 0o644); err != nil {
		return err
	}
	_ = os.Chmod(tmp, 0o644) // as in makeDir
	return os.Rename(tmp, filepath.Join(dir, name))
}
