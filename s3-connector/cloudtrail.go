package main

import (
	"encoding/json/v2"
	"errors"
	"log/slog"
	"net/url"
	"strings"
	"time"
)

var actions = map[string]string{
	"PutObject":    "OBJECT_UPLOADED",
	"GetObject":    "OBJECT_READ",
	"CopyObject":   "OBJECT_COPIED",
	"DeleteObject": "OBJECT_DELETED",
}

// record holds the CloudTrail fields we use. AWS sends null for
// requestParameters or responseElements when there are none.
type record struct {
	EventID      string    `json:"eventID"`
	EventName    string    `json:"eventName"`
	EventSource  string    `json:"eventSource"`
	EventTime    time.Time `json:"eventTime"`
	ErrorCode    string    `json:"errorCode"`
	UserIdentity struct {
		Type           string `json:"type"`
		PrincipalID    string `json:"principalId"`
		ARN            string `json:"arn"`
		SessionContext struct {
			SessionIssuer struct {
				ARN string `json:"arn"`
			} `json:"sessionIssuer"`
		} `json:"sessionContext"`
	} `json:"userIdentity"`
	RequestParameters struct {
		BucketName string `json:"bucketName"`
		Key        string `json:"key"`
		VersionID  string `json:"versionId"`
		CopySource string `json:"x-amz-copy-source"`
	} `json:"requestParameters"`
	ResponseElements struct {
		VersionID string `json:"x-amz-version-id"`
	} `json:"responseElements"`
}

type mapper struct {
	ignored map[string]bool // principal ARNs
	log     *slog.Logger
}

// toEvent returns nil without an error for records we deliberately ignore.
// An error means the record should have been tracked but cannot be.
func (m mapper) toEvent(raw []byte) (*event, error) {
	// Unrelated CloudTrail events may use other types for these fields, so
	// look at the name before decoding the rest.
	var kind struct {
		EventName   string `json:"eventName"`
		EventSource string `json:"eventSource"`
	}
	if err := json.Unmarshal(raw, &kind); err != nil {
		return nil, errors.New("not a CloudTrail record")
	}
	action, tracked := actions[kind.EventName]
	if !tracked || (kind.EventSource != "" && kind.EventSource != "s3.amazonaws.com") {
		m.log.Debug("record ignored", "event_name", kind.EventName, "event_source", kind.EventSource)
		return nil, nil
	}

	var r record
	if err := json.Unmarshal(raw, &r); err != nil {
		return nil, errors.New("record has a field of the wrong type")
	}
	id := r.UserIdentity
	if r.ErrorCode != "" || m.ignored[id.ARN] || m.ignored[id.SessionContext.SessionIssuer.ARN] {
		return nil, nil
	}

	req := r.RequestParameters
	if r.EventID == "" || r.EventTime.IsZero() || req.BucketName == "" || req.Key == "" {
		return nil, errors.New("record has no event ID, time, bucket or key")
	}
	e := &event{
		SchemaVersion: 1,
		EventID:       "s3:" + r.EventID,
		Source:        "aws_s3",
		Action:        action,
		OccurredAt:    r.EventTime.UTC(),
		Actor:         actor{RawID: actorID(r)},
		Resource:      object{Bucket: req.BucketName, Key: req.Key, VersionID: optional(req.VersionID)},
	}
	if action == "OBJECT_UPLOADED" || action == "OBJECT_COPIED" {
		// The new version's ID is only known from the response.
		e.Resource.VersionID = optional(r.ResponseElements.VersionID)
		if e.Resource.VersionID == nil {
			return nil, errors.New("upload or copy has no version ID; is bucket versioning enabled?")
		}
	}
	if action == "OBJECT_COPIED" {
		source, err := parseCopySource(req.CopySource)
		if err != nil {
			return nil, err
		}
		e.CopySource = source
	}
	return e, nil
}

func actorID(r record) string {
	switch id := r.UserIdentity; {
	case id.ARN != "":
		return id.ARN
	case id.PrincipalID != "":
		return id.PrincipalID
	default:
		return "unknown:" + id.Type
	}
}

// parseCopySource reads "[/]bucket/key[?versionId=ID]", where bucket and key
// are URL-encoded. The version is split off before decoding, because an
// encoded "?" belongs to the key.
func parseCopySource(s string) (*object, error) {
	path, version, _ := strings.Cut(s, "?versionId=")
	// PathUnescape, unlike QueryUnescape, keeps "+", which is legal in a key.
	path, err := url.PathUnescape(path)
	if err != nil {
		return nil, errors.New("copy source is not valid URL encoding")
	}
	bucket, key, _ := strings.Cut(strings.TrimPrefix(path, "/"), "/")
	if bucket == "" || key == "" {
		return nil, errors.New("copy source has no bucket or key")
	}
	return &object{Bucket: bucket, Key: key, VersionID: optional(version)}, nil
}

func optional(s string) *string {
	if s == "" {
		return nil
	}
	return &s
}
