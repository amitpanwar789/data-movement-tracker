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
	Resource      *struct{} `json:"resource"`    // always null for prompts
	CopySource    *struct{} `json:"copy_source"` // always null for prompts
	Prompt        prompt    `json:"prompt"`
}

type actor struct {
	RawID string `json:"raw_id"`
}

type prompt struct {
	Model        string    `json:"model"`
	RedactedText string    `json:"redacted_text"`
	Decision     string    `json:"decision"`
	PolicyID     *string   `json:"policy_id"`
	Findings     []finding `json:"findings"`
}

type finding struct {
	DataType      string   `json:"data_type"`
	DistinctCount int      `json:"distinct_count"`
	Fingerprints  []string `json:"fingerprints"`
}
