package main

import (
	"context"
	"encoding/json/jsontext"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io/fs"
	"log/slog"
	"math"
	"os"
	"path/filepath"
)

// batch is one CloudTrail log file. Records stay undecoded so that one bad
// record cannot spoil the others.
type batch struct {
	Name    string
	Records []jsontext.Value
}

// RecordSource supplies CloudTrail records. A batch that is not acknowledged
// is returned again, so nothing is lost if publishing it fails.
type RecordSource interface {
	// Next returns the oldest unacknowledged batch, or nil if there is none.
	Next(ctx context.Context) (*batch, error)
	Ack(ctx context.Context, b *batch) error
}

// folderSource reads *.json files from a folder in filename order. The folder
// is read-only, so finished files are remembered in memory: after a restart
// they are published again, which is harmless because event IDs are stable.
type folderSource struct {
	dir     string
	done    map[string]bool
	metrics *metrics
	log     *slog.Logger
}

func newFolderSource(dir string, m *metrics, log *slog.Logger) *folderSource {
	return &folderSource{dir: dir, done: map[string]bool{}, metrics: m, log: log}
}

func (s *folderSource) Next(context.Context) (*batch, error) {
	entries, err := os.ReadDir(s.dir) // sorted by filename
	if err != nil {
		s.metrics.filesWaiting.Set(math.NaN()) // not known, which is not the same as 0
		return nil, fmt.Errorf("read inbox: %w", err)
	}
	var waiting []string
	for _, entry := range entries {
		if name := entry.Name(); !s.done[name] && entry.Type().IsRegular() && filepath.Ext(name) == ".json" {
			waiting = append(waiting, name)
		}
	}
	s.metrics.filesWaiting.Set(float64(len(waiting)))
	for _, name := range waiting {
		data, err := os.ReadFile(filepath.Join(s.dir, name))
		if errors.Is(err, fs.ErrPermission) {
			s.log.Warn("no permission to read file, will retry", "file", name)
			continue // one unreadable file must not hold up the rest
		}
		if err != nil {
			return nil, fmt.Errorf("read inbox file: %w", err)
		}
		var file struct {
			Records []jsontext.Value `json:"Records"`
		}
		// Lenient here, strict per record: a record with a duplicate field or bad
		// UTF-8 is then rejected alone instead of with the whole file.
		err = json.Unmarshal(data, &file, jsontext.AllowDuplicateNames(true), jsontext.AllowInvalidUTF8(true))
		if err != nil || file.Records == nil {
			s.log.Warn("malformed file skipped", "file", name)
			s.metrics.files.WithLabelValues("malformed").Inc()
			s.done[name] = true
			continue
		}
		return &batch{Name: name, Records: file.Records}, nil
	}
	return nil, nil
}

func (s *folderSource) Ack(_ context.Context, b *batch) error {
	s.done[b.Name] = true
	return nil
}
