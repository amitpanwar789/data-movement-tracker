package main

import (
	"encoding/json/v2"
	"log/slog"
	"testing"
	"time"
)

type fields = map[string]any

const xena = "arn:aws:iam::111122223333:user/xena"

// ctRecord builds a CloudTrail record; overrides replace whole top-level fields.
func ctRecord(name string, overrides fields) fields {
	r := fields{
		"eventID":           "id-1",
		"eventName":         name,
		"eventSource":       "s3.amazonaws.com",
		"eventTime":         "2027-01-04T10:05:00Z",
		"userIdentity":      fields{"type": "IAMUser", "principalId": "AIDAXENA", "arn": xena},
		"requestParameters": fields{"bucketName": "prod-data", "key": "customers.csv"},
		"responseElements":  nil,
	}
	for k, v := range overrides {
		r[k] = v
	}
	return r
}

func toJSON(t *testing.T, v any) []byte {
	t.Helper()
	data, err := json.Marshal(v)
	if err != nil {
		t.Fatal(err)
	}
	return data
}

func testMapper(ignored ...string) mapper {
	m := mapper{ignored: map[string]bool{}, log: slog.New(slog.DiscardHandler)}
	for _, arn := range ignored {
		m.ignored[arn] = true
	}
	return m
}

func TestToEventMapsEachAction(t *testing.T) {
	version := fields{"x-amz-version-id": "v7"}
	v := func(s string) *string { return &s }
	tests := []struct {
		name       string
		record     fields
		action     string
		versionID  *string
		copySource *object
	}{
		{"upload", ctRecord("PutObject", fields{"responseElements": version}), "OBJECT_UPLOADED", v("v7"), nil},
		{"read of the current version", ctRecord("GetObject", nil), "OBJECT_READ", nil, nil},
		{"read of a named version", ctRecord("GetObject", fields{"requestParameters": fields{"bucketName": "prod-data", "key": "customers.csv", "versionId": "v3"}}),
			"OBJECT_READ", v("v3"), nil},
		{"copy", ctRecord("CopyObject", fields{"responseElements": version, "requestParameters": fields{
			"bucketName": "prod-data", "key": "customers.csv", "x-amz-copy-source": "src/a.csv?versionId=v1"}}),
			"OBJECT_COPIED", v("v7"), &object{"src", "a.csv", v("v1")}},
		{"delete ignores the delete marker's version", ctRecord("DeleteObject", fields{"responseElements": version}), "OBJECT_DELETED", nil, nil},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			got, err := testMapper().toEvent(toJSON(t, tt.record))
			if err != nil {
				t.Fatal(err)
			}
			want := event{
				SchemaVersion: 1, EventID: "s3:id-1", Source: "aws_s3", Action: tt.action,
				OccurredAt: time.Date(2027, 1, 4, 10, 5, 0, 0, time.UTC),
				Actor:      actor{xena},
				Resource:   object{"prod-data", "customers.csv", tt.versionID},
				CopySource: tt.copySource,
			}
			if g, w := string(toJSON(t, got)), string(toJSON(t, want)); g != w {
				t.Errorf("got  %s\nwant %s", g, w)
			}
		})
	}
}

func TestToEventIgnores(t *testing.T) {
	const role = "arn:aws:iam::111122223333:role/processor"
	assumed := fields{"type": "AssumedRole", "arn": "arn:aws:sts::111122223333:assumed-role/processor/s1",
		"sessionContext": fields{"sessionIssuer": fields{"arn": role}}}
	tests := map[string]fields{
		"other event":           ctRecord("ListObjects", nil),
		"other event's types":   ctRecord("PutBucketPolicy", fields{"requestParameters": fields{"bucketName": []int{1}}}),
		"other service":         ctRecord("GetObject", fields{"eventSource": "mediastore.amazonaws.com"}),
		"failed call":           ctRecord("GetObject", fields{"errorCode": "AccessDenied"}),
		"ignored user":          ctRecord("GetObject", nil),
		"ignored session role":  ctRecord("GetObject", fields{"userIdentity": assumed}),
		"failed upload, no IDs": ctRecord("PutObject", fields{"errorCode": "AccessDenied", "requestParameters": nil}),
	}
	for name, r := range tests {
		t.Run(name, func(t *testing.T) {
			if got, err := testMapper(xena, role).toEvent(toJSON(t, r)); got != nil || err != nil {
				t.Errorf("got %v, %v; want the record ignored", got, err)
			}
		})
	}
}

func TestToEventRejects(t *testing.T) {
	version := fields{"x-amz-version-id": "v1"}
	tests := map[string]any{
		"not an object":            "text",
		"upload without a version": ctRecord("PutObject", nil),
		"copy without a version":   ctRecord("CopyObject", fields{"requestParameters": fields{"bucketName": "b", "key": "k", "x-amz-copy-source": "b/k"}}),
		"copy without a source":    ctRecord("CopyObject", fields{"responseElements": version}),
		"no event ID":              ctRecord("GetObject", fields{"eventID": ""}),
		"no time":                  ctRecord("GetObject", fields{"eventTime": nil}),
		"bad time":                 ctRecord("GetObject", fields{"eventTime": "yesterday"}),
		"no request parameters":    ctRecord("GetObject", fields{"requestParameters": nil}),
		"wrong type":               ctRecord("GetObject", fields{"requestParameters": fields{"bucketName": 5}}),
	}
	for name, r := range tests {
		t.Run(name, func(t *testing.T) {
			if got, err := testMapper().toEvent(toJSON(t, r)); err == nil {
				t.Errorf("got %v, want an error", got)
			}
		})
	}
}

func TestActorFallback(t *testing.T) {
	tests := []struct {
		identity any
		want     string
	}{
		{fields{"type": "IAMUser", "principalId": "P", "arn": "A"}, "A"},
		{fields{"type": "AWSAccount", "principalId": "P"}, "P"},
		{fields{"type": "AWSService"}, "unknown:AWSService"},
		{nil, "unknown:"},
	}
	for _, tt := range tests {
		got, err := testMapper().toEvent(toJSON(t, ctRecord("GetObject", fields{"userIdentity": tt.identity})))
		if err != nil || got.Actor.RawID != tt.want {
			t.Errorf("identity %v: got %+v, %v; want %q", tt.identity, got, err, tt.want)
		}
	}
}

func TestParseCopySource(t *testing.T) {
	tests := []struct{ in, bucket, key, version string }{
		{"b/k.csv", "b", "k.csv", ""},
		{"/b/k.csv", "b", "k.csv", ""},
		{"b/dir/k.csv?versionId=v1", "b", "dir/k.csv", "v1"},
		{"b%2Fdir%2Fk.csv", "b", "dir/k.csv", ""},
		{"%2Fb%2Fk.csv?versionId=v1", "b", "k.csv", "v1"},
		{"b/my%20file%2B1.csv", "b", "my file+1.csv", ""},
		{"b/a+b.csv", "b", "a+b.csv", ""},
		{"b/caf%C3%A9.csv", "b", "café.csv", ""},
		{"b/what%3FversionId=x.csv?versionId=v2", "b", "what?versionId=x.csv", "v2"},
		{"b/k?versionId=", "b", "k", ""},
	}
	for _, tt := range tests {
		got, err := parseCopySource(tt.in)
		if err != nil {
			t.Errorf("%s: %v", tt.in, err)
			continue
		}
		version := ""
		if got.VersionID != nil {
			version = *got.VersionID
		}
		if got.Bucket != tt.bucket || got.Key != tt.key || version != tt.version {
			t.Errorf("%s: got %q %q %q", tt.in, got.Bucket, got.Key, version)
		}
	}
	for _, in := range []string{"", "/", "bucket", "bucket/", "b/%zz", "?versionId=v"} {
		if got, err := parseCopySource(in); err == nil {
			t.Errorf("%q: got %+v, want an error", in, got)
		}
	}
}
