package main

import "time"

// event is the activity.v1 Kafka message (contracts/event.schema.json).
type event struct {
	SchemaVersion int       `json:"schema_version"`
	EventID       string    `json:"event_id"`
	Source        string    `json:"source"`
	Action        string    `json:"action"`
	OccurredAt    time.Time `json:"occurred_at"`
	Actor         actor     `json:"actor"`
	Resource      object    `json:"resource"`
	CopySource    *object   `json:"copy_source"`
	Prompt        *struct{} `json:"prompt"` // always null for S3 events
}

type actor struct {
	RawID string `json:"raw_id"`
}

type object struct {
	Bucket    string  `json:"bucket"`
	Key       string  `json:"key"`
	VersionID *string `json:"version_id"` // nil means "current at occurred_at"
}

func (e event) kafkaKey() string { return e.Resource.Bucket + "/" + e.Resource.Key }
