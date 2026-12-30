package main

import (
	"cmp"
	"embed"
	"encoding/json/v2"
	"errors"
	"fmt"
	"io"
	"log/slog"
	"mime"
	"net/http"
	"regexp"
	"slices"
	"strconv"
)

const (
	maxBody  = 16 << 10
	maxCount = 1000
)

var (
	people  = []string{"xena", "yash", "rahul"}
	buckets = []string{"prod-data", "team-data", "public-site"}
	// A key becomes a folder path, so this also keeps us inside OBJECTS_DIR: there is
	// exactly one "/", and neither part can start with a dot.
	keyPattern = regexp.MustCompile(`^play-[a-z0-9]{1,12}/[A-Za-z0-9][A-Za-z0-9._-]{0,60}[.](csv|txt|docx|pdf)$`)
)

// The same policy as a Word file, and as a PDF after an edit. Made by processor/src/test/resources/files/make.py.
//
//go:embed samples
var samples embed.FS

type server struct{ store *store }

func newHandler(s *store) http.Handler {
	srv := &server{store: s}
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) { io.WriteString(w, "ok") })
	mux.HandleFunc("POST /sim/uploads", handle(srv.upload))
	mux.HandleFunc("POST /sim/copies", handle(srv.copy))
	mux.HandleFunc("POST /sim/reads", handle(srv.read))
	mux.HandleFunc("POST /sim/edits", handle(srv.edit))
	mux.HandleFunc("POST /sim/held/{event_id}/release", handle(srv.release))
	mux.HandleFunc("GET /sim/values", handle(srv.values))
	return mux
}

// handle turns a function that returns a result or an error into a handler.
func handle(action func(*http.Request) (any, error)) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		// Another website can make the browser send us a form or plain text, but for JSON the
		// browser first asks our permission, which we never give (no CORS headers).
		mediaType, _, _ := mime.ParseMediaType(r.Header.Get("Content-Type"))
		if r.Method == http.MethodPost && mediaType != "application/json" {
			respond(w, http.StatusUnsupportedMediaType, errorBody("Content-Type must be application/json"))
			return
		}
		r.Body = http.MaxBytesReader(w, r.Body, maxBody)

		result, err := action(r)
		var bad badInput
		switch {
		case err == nil:
			respond(w, http.StatusOK, result)
		case errors.As(err, &bad):
			respond(w, http.StatusBadRequest, errorBody(bad.Error()))
		case errors.Is(err, errNotFound) && r.PathValue("event_id") != "":
			respond(w, http.StatusNotFound, errorBody("this log is not being held back"))
		case errors.Is(err, errNotFound):
			respond(w, http.StatusNotFound, errorBody("this file does not exist"))
		default:
			slog.Error("request failed", "path", r.URL.Path, "error", err)
			respond(w, http.StatusInternalServerError, errorBody("the simulator could not read or write its files"))
		}
	}
}

func errorBody(message string) any { return map[string]string{"error": message} }

func respond(w http.ResponseWriter, status int, body any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	json.MarshalWrite(w, body)
}

func (s *server) upload(r *http.Request) (any, error) {
	var in struct {
		Person string `json:"person"`
		Bucket string `json:"bucket"`
		Key    string `json:"key"`
		Count  *int   `json:"count"` // a pointer, to tell a missing number from 0
		Sample string `json:"sample"`
	}
	if err := decode(r, &in); err != nil {
		return nil, err
	}
	target := object{in.Bucket, in.Key}
	// cmp.Or returns the first error that is not nil.
	if err := cmp.Or(checkPerson(in.Person), checkObject(target)); err != nil {
		return nil, err
	}
	if (in.Count == nil) == (in.Sample == "") {
		return nil, badInput("give either count or sample")
	}
	if in.Sample != "" {
		content, err := samples.ReadFile("samples/" + in.Sample)
		if err != nil {
			return nil, badInput("sample must be policy.docx or policy-edited.pdf")
		}
		return s.store.uploadContent(in.Person, target, content)
	}
	if err := checkNumber("count", in.Count, 0); err != nil {
		return nil, err
	}
	return s.store.upload(in.Person, target, *in.Count)
}

func (s *server) copy(r *http.Request) (any, error) {
	var in struct {
		Person string `json:"person"`
		Source object `json:"source"`
		Target object `json:"target"`
	}
	if err := decode(r, &in); err != nil {
		return nil, err
	}
	if err := cmp.Or(checkPerson(in.Person), checkObject(in.Source), checkObject(in.Target)); err != nil {
		return nil, err
	}
	return s.store.copy(in.Person, in.Source, in.Target)
}

func (s *server) read(r *http.Request) (any, error) {
	var in struct {
		Person string `json:"person"`
		Source object `json:"source"`
		Hold   bool   `json:"hold"`
	}
	if err := decode(r, &in); err != nil {
		return nil, err
	}
	if err := cmp.Or(checkPerson(in.Person), checkObject(in.Source)); err != nil {
		return nil, err
	}
	return s.store.read(in.Person, in.Source, in.Hold)
}

func (s *server) edit(r *http.Request) (any, error) {
	var in struct {
		Person string `json:"person"`
		Source object `json:"source"`
		Target object `json:"target"`
		Keep   *int   `json:"keep"`
		Add    *int   `json:"add"`
	}
	if err := decode(r, &in); err != nil {
		return nil, err
	}
	if err := cmp.Or(checkPerson(in.Person), checkObject(in.Source), checkObject(in.Target),
		checkNumber("keep", in.Keep, 0), checkNumber("add", in.Add, 0)); err != nil {
		return nil, err
	}
	return s.store.edit(in.Person, in.Source, in.Target, *in.Keep, *in.Add)
}

func (s *server) release(r *http.Request) (any, error) {
	return s.store.release(r.PathValue("event_id"))
}

func (s *server) values(r *http.Request) (any, error) {
	query := r.URL.Query()
	source := object{query.Get("bucket"), query.Get("key")}
	count, err := strconv.Atoi(query.Get("count"))
	if err != nil {
		return nil, badInput("count must be a whole number")
	}
	if err := cmp.Or(checkObject(source), checkNumber("count", &count, 1)); err != nil {
		return nil, err
	}
	content, err := s.store.newest(source)
	if err != nil {
		return nil, err
	}
	values := fromCSV(content)
	return values[:min(count, len(values))], nil
}

// decode reads the body strictly, so that a typo in a field name is an error.
func decode(r *http.Request, into any) error {
	if err := json.UnmarshalRead(r.Body, into, json.RejectUnknownMembers(true)); err != nil {
		return badInput("the body must be a small JSON object with the documented fields only")
	}
	return nil
}

func checkPerson(person string) error {
	if !slices.Contains(people, person) {
		return badInput(fmt.Sprintf("person must be one of %v", people))
	}
	return nil
}

func checkObject(o object) error {
	if !slices.Contains(buckets, o.Bucket) {
		return badInput(fmt.Sprintf("bucket must be one of %v", buckets))
	}
	if !keyPattern.MatchString(o.Key) {
		return badInput("key must look like play-abc123/name.csv, .txt, .docx or .pdf")
	}
	return nil
}

func checkNumber(name string, n *int, minimum int) error {
	if n == nil || *n < minimum || *n > maxCount {
		return badInput(fmt.Sprintf("%s must be from %d to %d", name, minimum, maxCount))
	}
	return nil
}
